package org.leafreader.android.peer

import android.content.Context
import computer.iroh.BiStream
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointBuilder
import computer.iroh.EndpointId
import computer.iroh.Incoming
import computer.iroh.IrohAndroid
import computer.iroh.LogLevel
import computer.iroh.RelayMode
import computer.iroh.setLogLevel
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.leafreader.android.core.epub.EpubBudgetLimits
import org.leafreader.android.core.fonts.FontCatalogManager
import org.leafreader.android.core.model.LibraryBookRecord
import org.leafreader.android.core.peer.PairingCrypto
import org.leafreader.android.core.peer.PairingTicket
import org.leafreader.android.core.peer.PeerFrameCodec
import org.leafreader.android.core.peer.PeerProtocolLimits
import org.leafreader.android.core.store.LeafLibraryService

internal class RemoteOllamaFailure(val code: String) : Exception(code)

data class SyncedCredentialWire(
    val provider: String,
    val versionId: String,
    val updatedAtMs: Long,
    val updatedBy: String,
    val tombstone: Boolean,
    val configurationJson: JSONObject?,
    val availabilityState: String?,
    val availabilityResetAt: Long?,
)

interface AndroidCredentialSyncCallbacks {
    fun exportLocalCredentials(deviceId: String): List<SyncedCredentialWire>
    fun applySyncedCredential(item: SyncedCredentialWire)
    fun onLastPeerUnpaired()
}

data class LocalCatalogBookInfo(
    val contentHash: String,
    val title: String,
    val author: String,
    val packageId: String?,
    val fileSizeBytes: Long?,
    val overallProgress: Double,
    val lastOpenedAtMs: Long,
    val available: Boolean,
)

data class LocalBookStreamInfo(
    val contentHash: String,
    val title: String,
    val author: String,
    val packageId: String?,
    val fileSizeBytes: Long,
    val inputStream: InputStream,
)

data class ReceivedBookImportOutcome(
    val ok: Boolean,
    val outcome: String, // imported | relinked | already_present | error
    val bookId: String?,
    val title: String?,
    val author: String?,
    val errorCode: String?,
)

interface AndroidPeerBookTransferHost {
    fun listLocalCatalogBooks(): List<LocalCatalogBookInfo>
    fun openBookInputStream(contentHash: String): LocalBookStreamInfo?
    fun isLocalBookReadableByHash(contentHash: String): LocalCatalogBookInfo?
    fun importReceivedBook(tempFile: File, expectedSha256: String): ReceivedBookImportOutcome
}

internal data class AndroidPendingFreshImport(
    val bookId: String,
    val contentHash: String,
    val title: String,
    val remoteProgress: Double,
    val remoteLocatorJson: String?,
    val remotePositionUpdatedAtMs: Long,
    val remotePositionUpdatedBy: String?,
    val remoteLastOpenedAtMs: Long,
)

internal data class AndroidPendingLegacyConflict(
    val bookId: String,
    val contentHash: String,
    val title: String,
    val localProgress: Double,
    val remoteProgress: Double,
    val remoteLocatorJson: String?,
    val remotePositionUpdatedAtMs: Long,
    val remoteLastOpenedAtMs: Long,
)

internal data class AndroidPendingEditionCandidate(
    val localBookId: String,
    val localTitle: String,
    val packageId: String,
    val remoteProgress: Double,
    val portableLocatorJson: String,
    val remotePositionUpdatedAtMs: Long,
    val remotePositionUpdatedBy: String?,
    val remoteLastOpenedAtMs: Long,
)

internal data class AndroidPendingActiveUpdate(
    val bookId: String,
    val title: String,
    val locatorJson: String?,
    val overallProgress: Double,
    val positionUpdatedAtMs: Long,
    val positionUpdatedBy: String?,
    val mergedLastOpenedAtMs: Long,
)

internal data class AndroidPairingUiState(
    val state: String, // idle | connecting | waiting_for_peer | awaiting_confirmation | completed | failed
    val sas: String? = null,
    val ticket: String? = null,
    val expiresAtMs: Long? = null,
    val peerDeviceName: String? = null,
    val peerPlatform: String? = null,
    val peerEndpointId: String? = null,
    val reason: String? = null,
)

internal class ActiveHostedPairing(
    val secret: ByteArray,
    val ticket: String,
    val expiresAtMs: Long,
    var failedAttempts: Int = 0,
    var inFlight: Boolean = false,
    var confirmDeferred: CompletableDeferred<Boolean>? = null,
    var expiryJob: Job? = null,
)

internal data class AndroidPeerStatusSnapshot(
    val online: Boolean,
    val pathType: String, // direct | relayed | offline
    val serverDeviceName: String? = null,
    val librarySyncCapable: Boolean = false,
    val credentialSyncCapable: Boolean = false,
    val remoteOllamaCapable: Boolean = false,
    val remoteAnkiCapable: Boolean = false,
    val ollamaState: String? = null,
    val ollamaReason: String? = null,
    val ollamaPinOwner: String? = null,
    val ollamaExpiresAt: Long? = null,
)

class AndroidPeerClient(
    context: Context,
    private val libraryService: LeafLibraryService,
    private val fontCatalogManager: FontCatalogManager,
    private val credentialCallbacks: AndroidCredentialSyncCallbacks,
    private val bookTransferHost: AndroidPeerBookTransferHost,
) {
    companion object {
        private val irohInitialized = AtomicBoolean(false)
        private const val PROGRESS_EPSILON = 0.001
        private const val DEFAULT_FONT_FAMILY = "Liberation Sans Reader"
    }

    private val appContext = context.applicationContext
    private val store = AndroidPeerStore(appContext)
    private val dispatcher = Executors.newFixedThreadPool(4).asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val endpointMutex = Mutex()

    @Volatile private var endpoint: Endpoint? = null
    @Volatile private var localEndpointId: String? = null
    @Volatile private var identityUnreadable: Boolean = false
    @Volatile private var foregrounded: Boolean = false
    @Volatile private var destroyed: Boolean = false

    private val stateLock = Any()
    private var pairingUiState = AndroidPairingUiState("idle")
    private var pairingConfirmDeferred: CompletableDeferred<Boolean>? = null
    private var activePairingJob: Job? = null
    private var hostedPairing: ActiveHostedPairing? = null
    private var acceptLoopJob: Job? = null
    private val activeStreamsByPeer = mutableMapOf<String, Int>()

    private val freshImportPrompts = mutableListOf<AndroidPendingFreshImport>()
    private val legacyConflicts = mutableListOf<AndroidPendingLegacyConflict>()
    private val editionCandidates = mutableListOf<AndroidPendingEditionCandidate>()
    private val activeSessionUpdates = mutableListOf<AndroidPendingActiveUpdate>()
    private var lastSyncAtMs: Long? = null
    private var lastSyncSkippedCount: Int = 0
    private var lastClockSkewMs: Long? = null
    private var lastPeerStatus: AndroidPeerStatusSnapshot? = null

    private fun ensureIrohRuntimeInitialized() {
        if (irohInitialized.compareAndSet(false, true)) {
            try {
                IrohAndroid.installAndroidContext(appContext)
            } catch (_: Throwable) {
                // Best-effort JNI context install; iroh-dns falls back to public resolvers if unavailable.
            }
            try {
                setLogLevel(LogLevel.ERROR)
            } catch (_: Throwable) {
                // Ignore if already initialized
            }
        }
    }

    fun onResume() {
        foregrounded = true
        if (!destroyed && store.getPreferences().librarySyncEnabled && store.listPairedPeers().isNotEmpty()) {
            scope.launch {
                try {
                    ensureEndpoint()
                } catch (_: Throwable) {
                    // Best-effort listener warm-up when foregrounded
                }
            }
        }
    }

    fun onPause() {
        foregrounded = false
        cancelPairing()
        scope.launch {
            shutdownEndpoint()
        }
    }

    fun onDestroy() {
        destroyed = true
        foregrounded = false
        cancelPairing()
        scope.launch {
            try {
                shutdownEndpoint()
            } finally {
                store.close()
                scope.cancel()
                dispatcher.close()
            }
        }
    }

    fun getDeviceId(): String = store.getOrCreateDeviceId()

    fun getReceivedBooksTreeUri(): String? = store.getPreferences().receivedBooksTreeUri

    fun setReceivedBooksFolder(treeUri: String?, label: String?): JSONObject {
        store.setReceivedBooksFolder(treeUri, label)
        return buildStatusJson()
    }

    internal fun getPeerStore(): AndroidPeerStore = store

    fun hasPairedPeers(): Boolean = store.listPairedPeers().isNotEmpty()

    internal fun primaryDesktopPeer(): AndroidPairedPeer? = store.listPairedPeers().firstOrNull()

    fun buildStatusJson(): JSONObject {
        val prefs = store.getPreferences()
        val peers = store.listPairedPeers()
        val pairing: AndroidPairingUiState
        val fresh: List<AndroidPendingFreshImport>
        val legacy: List<AndroidPendingLegacyConflict>
        val editions: List<AndroidPendingEditionCandidate>
        val activeUpdates: List<AndroidPendingActiveUpdate>
        val lastSync: Long?
        val skipped: Int
        val skew: Long?
        val peerLive: AndroidPeerStatusSnapshot?
        synchronized(stateLock) {
            pairing = pairingUiState
            fresh = freshImportPrompts.toList()
            legacy = legacyConflicts.toList()
            editions = editionCandidates.toList()
            activeUpdates = activeSessionUpdates.toList()
            lastSync = lastSyncAtMs
            skipped = lastSyncSkippedCount
            skew = lastClockSkewMs
            peerLive = lastPeerStatus
        }

        return JSONObject().apply {
            put("running", endpoint != null)
            put("identityError", identityUnreadable)
            localEndpointId?.let { put("endpointId", it) }
            put("receivedBooksFolder", prefs.receivedBooksLabel ?: "Documents/Books")
            put("receivedBooksCustomFolder", !prefs.receivedBooksTreeUri.isNullOrBlank())
            put("settings", JSONObject().apply {
                put("librarySyncEnabled", prefs.librarySyncEnabled)
                put("credentialSyncEnabled", prefs.credentialSyncEnabled)
                if (prefs.customRelayUrl != null) put("customRelayUrl", prefs.customRelayUrl)
                put("deviceName", prefs.deviceName)
            })
            put("peers", JSONArray().apply {
                peers.forEach { p ->
                    put(JSONObject().apply {
                        put("endpointId", p.endpointId)
                        put("deviceId", p.deviceId)
                        put("deviceName", p.deviceName)
                        put("platform", p.platform)
                        if (p.relayUrlHint != null) put("relayUrlHint", p.relayUrlHint)
                        put("pairedAt", p.pairedAtMs)
                        put("lastSeenAt", p.lastSeenAtMs)
                    })
                }
            })
            put("pairing", JSONObject().apply {
                put("state", pairing.state)
                pairing.sas?.let { put("sas", it) }
                pairing.ticket?.let { put("ticket", it) }
                pairing.expiresAtMs?.let { put("expiresAt", it) }
                pairing.peerDeviceName?.let { put("peerDeviceName", it) }
                pairing.peerPlatform?.let { put("peerPlatform", it) }
                pairing.peerEndpointId?.let { put("peerEndpointId", it) }
                pairing.reason?.let { put("reason", it) }
            })
            peerLive?.let { live ->
                put("liveStatus", JSONObject().apply {
                    put("online", live.online)
                    put("pathType", live.pathType)
                    live.serverDeviceName?.let { put("serverDeviceName", it) }
                    put("librarySyncCapable", live.librarySyncCapable)
                    put("credentialSyncCapable", live.credentialSyncCapable)
                    put("remoteOllamaCapable", live.remoteOllamaCapable)
                    put("remoteAnkiCapable", live.remoteAnkiCapable)
                    live.ollamaState?.let { put("ollamaState", it) }
                    live.ollamaReason?.let { put("ollamaReason", it) }
                    live.ollamaPinOwner?.let { put("ollamaPinOwner", it) }
                    live.ollamaExpiresAt?.let { put("ollamaExpiresAt", it) }
                })
            }
            put("pendingSync", JSONObject().apply {
                if (lastSync != null) put("lastSyncAt", lastSync) else put("lastSyncAt", JSONObject.NULL)
                put("lastSyncSkippedCount", skipped)
                if (skew != null) put("clockSkewWarningMs", skew) else put("clockSkewWarningMs", JSONObject.NULL)
                put("freshImportPrompts", JSONArray().apply {
                    fresh.forEach { item ->
                        put(JSONObject().apply {
                            put("bookId", item.bookId)
                            put("contentHash", item.contentHash)
                            put("title", item.title)
                            put("remoteProgress", item.remoteProgress)
                        })
                    }
                })
                put("legacyConflicts", JSONArray().apply {
                    legacy.forEach { item ->
                        put(JSONObject().apply {
                            put("bookId", item.bookId)
                            put("contentHash", item.contentHash)
                            put("title", item.title)
                            put("localProgress", item.localProgress)
                            put("remoteProgress", item.remoteProgress)
                        })
                    }
                })
                put("editionMatchCandidates", JSONArray().apply {
                    editions.forEach { item ->
                        put(JSONObject().apply {
                            put("localBookId", item.localBookId)
                            put("localTitle", item.localTitle)
                            put("packageId", item.packageId)
                            put("remoteProgress", item.remoteProgress)
                        })
                    }
                })
                put("activeSessionUpdates", JSONArray().apply {
                    activeUpdates.forEach { item ->
                        put(JSONObject().apply {
                            put("bookId", item.bookId)
                            put("title", item.title)
                            put("overallProgress", item.overallProgress)
                        })
                    }
                })
            })
        }
    }

    fun updatePreferences(
        librarySyncEnabled: Boolean?,
        credentialSyncEnabled: Boolean?,
        customRelayUrl: String?,
        clearRelayUrl: Boolean,
        deviceName: String?,
    ): JSONObject {
        val current = store.getPreferences()
        val nextRelay = if (clearRelayUrl) null else (customRelayUrl ?: current.customRelayUrl)
        if (nextRelay != null && !PairingTicket.isValidRelayUrl(nextRelay)) {
            throw IllegalArgumentException("INVALID_RELAY_URL")
        }
        val next = AndroidPeerPreferences(
            librarySyncEnabled = librarySyncEnabled ?: current.librarySyncEnabled,
            credentialSyncEnabled = credentialSyncEnabled ?: current.credentialSyncEnabled,
            customRelayUrl = nextRelay,
            deviceName = deviceName?.trim()?.take(80)?.ifEmpty { current.deviceName } ?: current.deviceName,
            receivedBooksTreeUri = current.receivedBooksTreeUri,
            receivedBooksLabel = current.receivedBooksLabel,
        )
        val relayChanged = current.customRelayUrl != next.customRelayUrl
        store.savePreferences(next)
        if (relayChanged) {
            scope.launch { shutdownEndpoint() }
        } else if (foregrounded && next.librarySyncEnabled && store.listPairedPeers().isNotEmpty()) {
            scope.launch {
                try {
                    ensureEndpoint()
                } catch (_: Throwable) {
                }
            }
        }
        return buildStatusJson()
    }

    fun startPairing(rawTicket: String): JSONObject {
        val parsed = PairingTicket.parse(rawTicket)
        if (parsed.isEmpty) {
            synchronized(stateLock) {
                pairingUiState = AndroidPairingUiState("failed", reason = "INVALID_TICKET")
            }
            return buildStatusJson()
        }
        val ticket = parsed.get()
        cancelPairing()
        val confirmDeferred = CompletableDeferred<Boolean>()
        synchronized(stateLock) {
            pairingConfirmDeferred = confirmDeferred
            pairingUiState = AndroidPairingUiState("connecting")
        }
        activePairingJob = scope.launch {
            val secret = ticket.pairingSecretBytes()
            var conn: Connection? = null
            try {
                val ep = ensureEndpoint()
                val androidId = ep.id().toString()
                val addr = EndpointAddr(
                    EndpointId.fromString(ticket.desktopEndpointId()),
                    ticket.relayUrlHint().orElse(null),
                    emptyList(),
                )
                conn = withTimeout(PeerProtocolLimits.CONNECT_TIMEOUT_MS) {
                    ep.connect(addr, PeerProtocolLimits.ALPN_PAIR.toByteArray(Charsets.UTF_8))
                }
                val verifiedRemoteId = conn.remoteId().toString()
                if (verifiedRemoteId != ticket.desktopEndpointId()) {
                    throw IllegalStateException("ENDPOINT_MISMATCH")
                }
                val bi = conn.openBi()
                val prefs = store.getPreferences()
                val initProof = PairingCrypto.computeInitiatorProof(secret, androidId, verifiedRemoteId)
                val initMsg = JSONObject().apply {
                    put("type", "pair_init")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("deviceId", store.getOrCreateDeviceId())
                    put("deviceName", prefs.deviceName)
                    put("platform", "android")
                    put("initiatorProof", initProof)
                }
                writeFrame(bi, initMsg, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)

                val resp = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS) {
                    readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
                }
                if (resp.optString("type") == "pair_reject") {
                    synchronized(stateLock) {
                        pairingUiState = AndroidPairingUiState("failed", reason = resp.optString("code", "PAIRING_REJECTED"))
                    }
                    return@launch
                }
                if (resp.optString("type") != "pair_challenge") {
                    synchronized(stateLock) {
                        pairingUiState = AndroidPairingUiState("failed", reason = "PROTOCOL_MISMATCH")
                    }
                    return@launch
                }
                val expectedResponderProof = PairingCrypto.computeResponderProof(secret, verifiedRemoteId, androidId)
                if (!PairingCrypto.verifyHexProofConstantTime(expectedResponderProof, resp.optString("responderProof"))) {
                    synchronized(stateLock) {
                        pairingUiState = AndroidPairingUiState("failed", reason = "PAIRING_INVALID_PROOF")
                    }
                    return@launch
                }
                val peerDeviceId = resp.getString("deviceId")
                val peerDeviceName = resp.getString("deviceName")
                val peerPlatform = resp.getString("platform")
                val sas = PairingCrypto.derivePairingSas(secret, androidId, verifiedRemoteId)

                synchronized(stateLock) {
                    pairingUiState = AndroidPairingUiState(
                        state = "awaiting_confirmation",
                        sas = sas,
                        peerDeviceName = peerDeviceName,
                        peerPlatform = peerPlatform,
                        peerEndpointId = verifiedRemoteId,
                    )
                }

                // Wait for explicit user confirmation on Android before sending pair_confirm.
                val localAccepted = withTimeout(PeerProtocolLimits.PAIRING_TTL_MS) { confirmDeferred.await() }
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "pair_confirm")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("accepted", localAccepted)
                    },
                    PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                )
                bi.send().finish()

                val desktopConfirm = withTimeout(PeerProtocolLimits.PAIRING_TTL_MS) {
                    readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
                }
                val remoteAccepted = desktopConfirm.optString("type") == "pair_confirm" &&
                    desktopConfirm.optBoolean("accepted", false)

                if (localAccepted && remoteAccepted) {
                    val now = System.currentTimeMillis()
                    store.upsertPairedPeer(
                        AndroidPairedPeer(
                            endpointId = verifiedRemoteId,
                            deviceId = peerDeviceId,
                            deviceName = peerDeviceName,
                            platform = peerPlatform,
                            relayUrlHint = ticket.relayUrlHint().orElse(null),
                            pairedAtMs = now,
                            lastSeenAtMs = now,
                            credentialSyncEnabled = false,
                        ),
                    )
                    synchronized(stateLock) {
                        pairingUiState = AndroidPairingUiState(
                            state = "completed",
                            peerDeviceName = peerDeviceName,
                            peerPlatform = peerPlatform,
                            peerEndpointId = verifiedRemoteId,
                        )
                    }
                } else {
                    synchronized(stateLock) {
                        pairingUiState = AndroidPairingUiState("failed", reason = "PAIRING_REJECTED")
                    }
                }
            } catch (_: CancellationException) {
                synchronized(stateLock) {
                    if (pairingUiState.state != "idle") {
                        pairingUiState = AndroidPairingUiState("failed", reason = "CANCELLED")
                    }
                }
            } catch (_: PeerIdentityUnreadableException) {
                identityUnreadable = true
                synchronized(stateLock) {
                    pairingUiState = AndroidPairingUiState("failed", reason = "PEER_IDENTITY_UNREADABLE")
                }
            } catch (_: Throwable) {
                synchronized(stateLock) {
                    pairingUiState = AndroidPairingUiState("failed", reason = "PEER_OFFLINE")
                }
            } finally {
                secret.fill(0)
                try {
                    conn?.close(0L, "pair_done".toByteArray(Charsets.UTF_8))
                } catch (_: Throwable) {
                }
            }
        }
        return buildStatusJson()
    }

    fun confirmPairing(accepted: Boolean): JSONObject {
        val deferred = synchronized(stateLock) { pairingConfirmDeferred ?: hostedPairing?.confirmDeferred }
        deferred?.complete(accepted)
        if (!accepted) {
            synchronized(stateLock) {
                pairingUiState = AndroidPairingUiState("failed", reason = "PAIRING_REJECTED")
            }
        }
        return buildStatusJson()
    }

    fun cancelPairing(): JSONObject {
        val job: Job?
        val deferred: CompletableDeferred<Boolean>?
        val hosted: ActiveHostedPairing?
        synchronized(stateLock) {
            job = activePairingJob
            activePairingJob = null
            deferred = pairingConfirmDeferred
            pairingConfirmDeferred = null
            hosted = hostedPairing
            hostedPairing = null
            pairingUiState = AndroidPairingUiState("idle")
        }
        deferred?.complete(false)
        job?.cancel()
        if (hosted != null) {
            hosted.expiryJob?.cancel()
            hosted.confirmDeferred?.complete(false)
            hosted.secret.fill(0)
        }
        return buildStatusJson()
    }

    suspend fun startHostingPairing(): JSONObject {
        cancelPairing()
        val ep = try {
            ensureEndpoint()
        } catch (_: PeerIdentityUnreadableException) {
            identityUnreadable = true
            synchronized(stateLock) {
                pairingUiState = AndroidPairingUiState("failed", reason = "PEER_IDENTITY_UNREADABLE")
            }
            return buildStatusJson()
        } catch (_: Throwable) {
            synchronized(stateLock) {
                pairingUiState = AndroidPairingUiState("failed", reason = "SERVICE_UNAVAILABLE")
            }
            return buildStatusJson()
        }
        withTimeoutOrNull(2_000L) {
            try { ep.online() } catch (_: Throwable) {}
        }
        val myEndpointId = ep.id().toString()
        val relayHint = try { ep.addr().relayUrl() } catch (_: Throwable) { null }
            ?: store.getPreferences().customRelayUrl
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val ticket = PairingTicket.format(myEndpointId, secret, relayHint)
        val expiresAtMs = System.currentTimeMillis() + PeerProtocolLimits.PAIRING_TTL_MS
        val active = ActiveHostedPairing(
            secret = secret,
            ticket = ticket,
            expiresAtMs = expiresAtMs,
        )
        active.expiryJob = scope.launch {
            delay(PeerProtocolLimits.PAIRING_TTL_MS)
            val shouldExpire = synchronized(stateLock) { hostedPairing === active }
            if (shouldExpire) {
                synchronized(stateLock) {
                    if (hostedPairing === active) {
                        hostedPairing = null
                        pairingUiState = AndroidPairingUiState("failed", reason = "PAIRING_EXPIRED")
                    }
                }
                active.confirmDeferred?.complete(false)
                active.secret.fill(0)
            }
        }
        synchronized(stateLock) {
            hostedPairing = active
            pairingUiState = AndroidPairingUiState(
                state = "waiting_for_peer",
                ticket = ticket,
                expiresAtMs = expiresAtMs,
            )
        }
        return buildStatusJson()
    }

    // --- Peer book catalog & on-demand transfer (Android client) ---

    fun getPeerBookCatalog(endpointId: String): JSONObject {
        val peer = store.getPairedPeer(endpointId) ?: throw RemoteOllamaFailure("NOT_FOUND")
        val (cached, lastSyncedAt) = store.listPeerBookCatalog(endpointId)
        val localResult = libraryService.listBooks()
        val localByHash = if (localResult.ok()) {
            localResult.value().associateBy { it.contentSha256() }
        } else {
            emptyMap()
        }
        return JSONObject().apply {
            put("endpointId", peer.endpointId)
            put("deviceName", peer.deviceName)
            put("platform", peer.platform)
            if (lastSyncedAt != null) put("lastSyncedAt", lastSyncedAt) else put("lastSyncedAt", JSONObject.NULL)
            put("books", JSONArray().apply {
                cached.forEach { item ->
                    val local = localByHash[item.contentHash]
                    put(JSONObject().apply {
                        put("peerEndpointId", peer.endpointId)
                        put("contentHash", item.contentHash)
                        put("title", item.title)
                        put("author", item.author)
                        if (item.packageId != null) put("packageId", item.packageId)
                        if (item.fileSizeBytes != null) put("fileSizeBytes", item.fileSizeBytes)
                        put("overallProgress", item.overallProgress)
                        put("lastOpenedAt", item.lastOpenedAtMs)
                        put("available", item.available)
                        put("syncedAt", item.syncedAtMs)
                        put("onThisDevice", local != null)
                        if (local != null) put("localBookId", local.bookId())
                    })
                }
            })
        }
    }

    suspend fun refreshPeerBookCatalog(endpointId: String): JSONObject {
        val peer = store.getPairedPeer(endpointId) ?: throw RemoteOllamaFailure("NOT_FOUND")
        val prefs = store.getPreferences()
        val deviceId = store.getOrCreateDeviceId()
        var conn: Connection? = null
        try {
            val (openedConn, _) = connectPeerRpc(peer)
            conn = openedConn
            val myRelay = try { endpoint?.addr()?.relayUrl() } catch (_: Throwable) { null }
                ?: prefs.customRelayUrl
            val allBooks = mutableListOf<AndroidPeerCatalogBook>()
            var cursor: String? = null
            var page = 0
            val nowMs = System.currentTimeMillis()

            do {
                if (page > 100) break
                val bi = openedConn.openBi()
                val reqId = UUID.randomUUID().toString()
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "book_catalog_request")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("requestId", reqId)
                        put("senderDeviceId", deviceId)
                        put("senderDeviceName", prefs.deviceName)
                        if (!myRelay.isNullOrBlank()) put("senderRelayUrl", myRelay)
                        if (cursor != null) put("cursor", cursor)
                    },
                    PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                )
                bi.send().finish()

                val resp = withTimeout(PeerProtocolLimits.CATALOG_TIMEOUT_MS) {
                    readFrameJson(bi, PeerProtocolLimits.MAX_SYNC_FRAME_BYTES)
                }
                if (resp.optString("type") == "rpc_error") {
                    throw RemoteOllamaFailure(resp.optString("code", "SERVICE_ERROR"))
                }
                if (resp.optString("type") != "book_catalog_response") {
                    throw RemoteOllamaFailure("INVALID_RESPONSE")
                }
                if (!resp.optBoolean("ok", false)) {
                    throw RemoteOllamaFailure(resp.optString("errorCode", "SERVICE_ERROR"))
                }
                val serverName = resp.optString("serverDeviceName").ifEmpty { null }
                if (serverName != null && serverName != peer.deviceName) {
                    store.updatePeerDeviceName(endpointId, serverName)
                }
                val arr = resp.optJSONArray("books")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val b = arr.getJSONObject(i)
                        val hash = b.optString("contentHash")
                        if (!hash.matches(Regex("^[0-9a-f]{64}$"))) continue
                        allBooks.add(
                            AndroidPeerCatalogBook(
                                contentHash = hash,
                                title = b.optString("title", "Untitled book").ifEmpty { "Untitled book" }.take(500),
                                author = b.optString("author", "").take(300),
                                packageId = b.optString("packageId").ifEmpty { null },
                                fileSizeBytes = if (b.has("fileSizeBytes") && !b.isNull("fileSizeBytes")) b.optLong("fileSizeBytes") else null,
                                overallProgress = b.optDouble("overallProgress", 0.0).coerceIn(0.0, 1.0),
                                lastOpenedAtMs = b.optLong("lastOpenedAt", 0L).coerceAtLeast(0L),
                                available = b.optBoolean("available", true),
                                syncedAtMs = nowMs,
                            ),
                        )
                    }
                }
                cursor = resp.optString("nextCursor").ifEmpty { null }
                page += 1
            } while (cursor != null)

            store.replacePeerBookCatalog(endpointId, allBooks, nowMs)
            return getPeerBookCatalog(endpointId)
        } catch (ex: RemoteOllamaFailure) {
            throw ex
        } catch (ex: Throwable) {
            android.util.Log.w("LeafPeer", "refreshPeerBookCatalog failed: ${ex.javaClass.simpleName}: ${ex.message}")
            throw RemoteOllamaFailure("PEER_OFFLINE")
        } finally {
            try { conn?.close(0L, "catalog_done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    suspend fun requestBookFromPeer(endpointId: String, contentHash: String): JSONObject {
        val peer = store.getPairedPeer(endpointId) ?: throw RemoteOllamaFailure("NOT_FOUND")
        val existingReadable = bookTransferHost.isLocalBookReadableByHash(contentHash)
        if (existingReadable != null) {
            val existingRec = libraryService.listBooks().value().firstOrNull { it.contentSha256() == contentHash }
            return JSONObject().apply {
                put("outcome", "already_present")
                if (existingRec != null) put("bookId", existingRec.bookId())
                put("title", existingReadable.title)
                put("author", existingReadable.author)
            }
        }

        var conn: Connection? = null
        var tempFile: File? = null
        try {
            val (openedConn, _) = connectPeerRpc(peer)
            conn = openedConn
            val bi = openedConn.openBi()
            val reqId = UUID.randomUUID().toString()
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "book_transfer_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", reqId)
                    put("contentHash", contentHash)
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()

            val header = withTimeout(PeerProtocolLimits.CATALOG_TIMEOUT_MS) {
                readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
            }
            when (header.optString("type")) {
                "book_transfer_error" -> {
                    val code = header.optString("code", "INTERNAL_ERROR")
                    throw RemoteOllamaFailure(code)
                }
                "rpc_error" -> {
                    throw RemoteOllamaFailure(header.optString("code", "SERVICE_ERROR"))
                }
                "book_transfer_start" -> {
                    // continue
                }
                else -> throw RemoteOllamaFailure("INVALID_RESPONSE")
            }

            if (header.optString("requestId") != reqId || header.optString("contentHash") != contentHash) {
                throw RemoteOllamaFailure("INVALID_RESPONSE")
            }
            val fileSizeBytes = header.optLong("fileSizeBytes", -1L)
            if (fileSizeBytes <= 0L || fileSizeBytes > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                throw RemoteOllamaFailure("TOO_LARGE")
            }

            val transferDir = File(appContext.cacheDir, "peer_book_transfers").apply { mkdirs() }
            val partFile = File(transferDir, "leaf-transfer-${UUID.randomUUID()}.part")
            tempFile = partFile

            val digest = MessageDigest.getInstance("SHA-256")
            val deadlineMs = System.currentTimeMillis() + PeerProtocolLimits.BOOK_TRANSFER_TIMEOUT_MS
            var remaining = fileSizeBytes
            FileOutputStream(partFile).use { fos ->
                while (remaining > 0L) {
                    val leftMs = deadlineMs - System.currentTimeMillis()
                    if (leftMs <= 0L) throw RemoteOllamaFailure("PEER_TIMEOUT")
                    val want = minOf(remaining, PeerProtocolLimits.BOOK_TRANSFER_CHUNK_BYTES.toLong()).toInt()
                    val chunk = withTimeout(leftMs) {
                        bi.recv().readExact(want.toUInt())
                    }
                    if (chunk.size != want) throw RemoteOllamaFailure("SOURCE_UNREADABLE")
                    digest.update(chunk)
                    fos.write(chunk)
                    remaining -= chunk.size.toLong()
                }
                fos.flush()
            }

            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualSha != contentHash) {
                throw RemoteOllamaFailure("SOURCE_CHANGED")
            }

            val imported = bookTransferHost.importReceivedBook(partFile, contentHash)
            if (!imported.ok) {
                throw RemoteOllamaFailure(imported.errorCode ?: "INVALID_EPUB")
            }
            return JSONObject().apply {
                put("outcome", imported.outcome)
                imported.bookId?.let { put("bookId", it) }
                put("title", imported.title ?: header.optString("title", "Untitled book"))
                put("author", imported.author ?: header.optString("author", ""))
            }
        } catch (ex: RemoteOllamaFailure) {
            throw ex
        } catch (ex: Throwable) {
            android.util.Log.w("LeafPeer", "requestBookFromPeer failed: ${ex.javaClass.simpleName}: ${ex.message}")
            throw RemoteOllamaFailure("PEER_OFFLINE")
        } finally {
            try { tempFile?.delete() } catch (_: Throwable) {}
            try { conn?.close(0L, "transfer_done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    suspend fun unpairPeer(endpointId: String): JSONObject {
        store.removePairedPeer(endpointId)
        if (store.listPairedPeers().isEmpty()) {
            credentialCallbacks.onLastPeerUnpaired()
            synchronized(stateLock) { lastPeerStatus = null }
        }
        return buildStatusJson()
    }

    suspend fun resetIdentity(): JSONObject {
        cancelPairing()
        shutdownEndpoint()
        store.resetIdentity()
        identityUnreadable = false
        credentialCallbacks.onLastPeerUnpaired()
        synchronized(stateLock) { lastPeerStatus = null }
        return buildStatusJson()
    }

    internal suspend fun queryPeerStatus(endpointId: String? = null): AndroidPeerStatusSnapshot {
        val peer = if (endpointId != null) store.getPairedPeer(endpointId) else primaryDesktopPeer()
        if (peer == null) {
            val offline = AndroidPeerStatusSnapshot(online = false, pathType = "offline")
            synchronized(stateLock) { lastPeerStatus = offline }
            return offline
        }
        var conn: Connection? = null
        try {
            val (openedConn, pathType) = connectPeerRpc(peer)
            conn = openedConn
            val bi = openedConn.openBi()
            val reqId = UUID.randomUUID().toString()
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "status_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", reqId)
                    put("senderDeviceId", store.getOrCreateDeviceId())
                    put("senderNowMs", System.currentTimeMillis())
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()
            val resp = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS * 2) {
                readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
            }
            if (resp.optString("type") != "status_response") {
                throw IllegalStateException("Unexpected status response")
            }
            val caps = resp.optJSONObject("capabilities")
            val ollama = resp.optJSONObject("ollamaStatus")
            val snap = AndroidPeerStatusSnapshot(
                online = true,
                pathType = pathType,
                serverDeviceName = resp.optString("serverDeviceName", peer.deviceName),
                librarySyncCapable = caps?.optBoolean("librarySync", false) ?: false,
                credentialSyncCapable = caps?.optBoolean("credentialSync", false) ?: false,
                remoteOllamaCapable = caps?.optBoolean("remoteOllama", false) ?: false,
                remoteAnkiCapable = caps?.optBoolean("remoteAnki", false) ?: false,
                ollamaState = ollama?.optString("state")?.ifEmpty { null },
                ollamaReason = ollama?.optString("reason")?.ifEmpty { null },
                ollamaPinOwner = ollama?.optString("pinOwner")?.ifEmpty { null },
                ollamaExpiresAt = if (ollama != null && ollama.has("expiresAt")) ollama.optLong("expiresAt") else null,
            )
            synchronized(stateLock) { lastPeerStatus = snap }
            return snap
        } catch (ex: Throwable) {
            android.util.Log.w("LeafPeer", "queryPeerStatus failed: ${ex.javaClass.simpleName}: ${ex.message}")
            val offline = AndroidPeerStatusSnapshot(online = false, pathType = "offline")
            synchronized(stateLock) { lastPeerStatus = offline }
            return offline
        } finally {
            try { conn?.close(0L, "done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    suspend fun syncWithPeer(endpointId: String? = null, allowClockSkewOverride: Boolean = false): JSONObject {
        val peer = (if (endpointId != null) store.getPairedPeer(endpointId) else primaryDesktopPeer())
            ?: throw RemoteOllamaFailure("PEER_OFFLINE")
        val prefs = store.getPreferences()
        val deviceId = store.getOrCreateDeviceId()

        var conn: Connection? = null
        try {
            val (openedConn, _) = connectPeerRpc(peer)
            conn = openedConn

            val localBooksResult = libraryService.listBooks()
            val localBooks = if (localBooksResult.ok()) localBooksResult.value() else emptyList()
            val localSettings = libraryService.getSettings().value()
            val outgoingCreds = if (prefs.credentialSyncEnabled) credentialCallbacks.exportLocalCredentials(deviceId) else null

            val allRemoteBooks = mutableListOf<JSONObject>()
            var remoteSettingsJson: JSONObject? = null
            var remoteCredsArray: JSONArray? = null
            var serverNowMs = System.currentTimeMillis()
            var serverCredSyncEnabled = false
            var cursor: String? = null
            var pageIndex = 0

            do {
                val bi = openedConn.openBi()
                val reqId = UUID.randomUUID().toString()
                val batchOffset = pageIndex * PeerProtocolLimits.MAX_SYNC_BATCH_BOOKS
                val batchBooks = if (batchOffset < localBooks.size) {
                    localBooks.subList(
                        batchOffset,
                        minOf(batchOffset + PeerProtocolLimits.MAX_SYNC_BATCH_BOOKS, localBooks.size),
                    )
                } else {
                    emptyList()
                }
                val req = JSONObject().apply {
                    put("type", "sync_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", reqId)
                    put("senderDeviceId", deviceId)
                    put("senderNowMs", System.currentTimeMillis())
                    if (cursor != null) put("cursor", cursor)
                    put("includeSettings", pageIndex == 0)
                    put("includeCredentials", pageIndex == 0 && prefs.credentialSyncEnabled)
                    if (pageIndex == 0) {
                        put("settings", buildLocalSettingsBundleJson(localSettings))
                    }
                    put("books", JSONArray().apply {
                        batchBooks.forEach { put(buildLocalBookEntryJson(it)) }
                    })
                    if (pageIndex == 0 && outgoingCreds != null) {
                        put("credentials", JSONArray().apply {
                            outgoingCreds.forEach { put(credentialWireToJson(it)) }
                        })
                    }
                }
                writeFrame(bi, req, PeerProtocolLimits.MAX_SYNC_FRAME_BYTES)
                bi.send().finish()

                val resp = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS * 3) {
                    readFrameJson(bi, PeerProtocolLimits.MAX_SYNC_FRAME_BYTES)
                }
                if (resp.optString("type") == "rpc_error") {
                    throw RemoteOllamaFailure(resp.optString("code", "SERVICE_ERROR"))
                }
                if (resp.optString("type") != "sync_response") {
                    throw RemoteOllamaFailure("INVALID_RESPONSE")
                }
                serverNowMs = resp.optLong("serverNowMs", System.currentTimeMillis())
                val caps = resp.optJSONObject("capabilities")
                serverCredSyncEnabled = caps?.optBoolean("credentialSync", false) ?: false
                if (pageIndex == 0) {
                    remoteSettingsJson = resp.optJSONObject("settings")
                    remoteCredsArray = resp.optJSONArray("credentials")
                }
                val respBooks = resp.optJSONArray("books")
                if (respBooks != null) {
                    for (i in 0 until respBooks.length()) {
                        allRemoteBooks.add(respBooks.getJSONObject(i))
                    }
                }
                cursor = resp.optString("nextCursor").ifEmpty { null }
                pageIndex += 1
            } while (cursor != null || pageIndex * PeerProtocolLimits.MAX_SYNC_BATCH_BOOKS < localBooks.size)

            reconcileIncomingSync(
                localBooks = localBooks,
                remoteBooks = allRemoteBooks,
                remoteSettings = remoteSettingsJson,
                remoteCredentials = if (prefs.credentialSyncEnabled && serverCredSyncEnabled) remoteCredsArray else null,
                serverNowMs = serverNowMs,
                allowClockSkewOverride = allowClockSkewOverride,
            )
            store.mergeSyncEntriesIntoPeerCatalog(peer.endpointId, allRemoteBooks, System.currentTimeMillis())
            // Opportunistically flush any locally queued Anki words over the same open connection.
            try {
                flushPendingAnkiOnConnection(openedConn)
            } catch (_: Throwable) {
                // Keep sync result successful even if remote Anki is disabled or unavailable.
            }
            return buildStatusJson()
        } finally {
            try { conn?.close(0L, "sync_done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    fun resolveFreshImport(bookId: String, applyRemote: Boolean): JSONObject {
        val prompt = synchronized(stateLock) {
            val idx = freshImportPrompts.indexOfFirst { it.bookId == bookId }
            if (idx >= 0) freshImportPrompts.removeAt(idx) else null
        } ?: return buildStatusJson()
        val now = System.currentTimeMillis()
        if (applyRemote) {
            libraryService.applySyncedLocator(
                prompt.bookId,
                prompt.remoteLocatorJson,
                prompt.remoteProgress,
                prompt.remotePositionUpdatedAtMs,
                prompt.remotePositionUpdatedBy,
                prompt.remoteLastOpenedAtMs,
                now,
            )
        } else {
            libraryService.markPositionKeepFresh(prompt.bookId, store.getOrCreateDeviceId(), now)
        }
        return buildStatusJson()
    }

    fun resolveLegacyConflict(bookId: String, choice: String): JSONObject {
        val conflict = synchronized(stateLock) {
            val idx = legacyConflicts.indexOfFirst { it.bookId == bookId }
            if (idx >= 0) legacyConflicts.removeAt(idx) else null
        } ?: return buildStatusJson()
        val now = System.currentTimeMillis()
        val deviceId = store.getOrCreateDeviceId()
        if (choice == "remote") {
            libraryService.applySyncedLocator(
                conflict.bookId,
                conflict.remoteLocatorJson,
                conflict.remoteProgress,
                maxOf(conflict.remotePositionUpdatedAtMs, now),
                deviceId,
                conflict.remoteLastOpenedAtMs,
                now,
            )
        } else {
            val existing = libraryService.listBooks().value().firstOrNull { it.bookId() == bookId }
            if (existing != null) {
                libraryService.applySyncedLocator(
                    existing.bookId(),
                    existing.locatorJson(),
                    existing.progress(),
                    maxOf(existing.positionUpdatedAtEpochMs(), now),
                    deviceId,
                    existing.lastOpenedAtEpochMs(),
                    now,
                )
            }
        }
        return buildStatusJson()
    }

    fun resolveEditionCandidate(localBookId: String, apply: Boolean): JSONObject {
        val candidate = synchronized(stateLock) {
            val idx = editionCandidates.indexOfFirst { it.localBookId == localBookId }
            if (idx >= 0) editionCandidates.removeAt(idx) else null
        } ?: return buildStatusJson()
        if (apply) {
            val now = System.currentTimeMillis()
            libraryService.applySyncedLocator(
                candidate.localBookId,
                candidate.portableLocatorJson,
                candidate.remoteProgress,
                maxOf(candidate.remotePositionUpdatedAtMs, now),
                store.getOrCreateDeviceId(),
                candidate.remoteLastOpenedAtMs,
                now,
            )
        }
        return buildStatusJson()
    }

    fun resolveActiveSessionUpdate(bookId: String, jumpToRemote: Boolean): JSONObject? {
        val update = synchronized(stateLock) {
            val idx = activeSessionUpdates.indexOfFirst { it.bookId == bookId }
            if (idx >= 0) activeSessionUpdates.removeAt(idx) else null
        } ?: return null
        if (!jumpToRemote) return null
        libraryService.applySyncedLocator(
            update.bookId,
            update.locatorJson,
            update.overallProgress,
            update.positionUpdatedAtMs,
            update.positionUpdatedBy,
            update.mergedLastOpenedAtMs,
            System.currentTimeMillis(),
        )
        return JSONObject().apply {
            put("bookId", update.bookId)
            put("overallProgress", update.overallProgress)
            if (update.locatorJson != null) put("locator", JSONObject(update.locatorJson))
        }
    }

    internal suspend fun loadRemoteOllama(endpointId: String? = null): AndroidPeerStatusSnapshot {
        val peer = (if (endpointId != null) store.getPairedPeer(endpointId) else primaryDesktopPeer())
            ?: throw RemoteOllamaFailure("PEER_OFFLINE")
        var conn: Connection? = null
        try {
            val (openedConn, pathType) = connectPeerRpc(peer)
            conn = openedConn
            val bi = openedConn.openBi()
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "ollama_load_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", UUID.randomUUID().toString())
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()
            val resp = withTimeout(PeerProtocolLimits.LOAD_TIMEOUT_MS) {
                readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
            }
            if (!resp.optBoolean("ok", false)) {
                throw RemoteOllamaFailure(resp.optString("errorCode", "load_failed"))
            }
            val ollama = resp.optJSONObject("status")
            val snap = AndroidPeerStatusSnapshot(
                online = true,
                pathType = pathType,
                serverDeviceName = peer.deviceName,
                remoteOllamaCapable = true,
                ollamaState = ollama?.optString("state")?.ifEmpty { "loaded" } ?: "loaded",
                ollamaPinOwner = ollama?.optString("pinOwner")?.ifEmpty { "remote" } ?: "remote",
                ollamaExpiresAt = if (ollama != null && ollama.has("expiresAt")) ollama.optLong("expiresAt") else null,
            )
            synchronized(stateLock) { lastPeerStatus = snap }
            return snap
        } catch (ex: RemoteOllamaFailure) {
            throw ex
        } catch (_: Throwable) {
            throw RemoteOllamaFailure("PEER_OFFLINE")
        } finally {
            try { conn?.close(0L, "done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    internal suspend fun unloadRemoteOllama(endpointId: String? = null): AndroidPeerStatusSnapshot {
        val peer = (if (endpointId != null) store.getPairedPeer(endpointId) else primaryDesktopPeer())
            ?: throw RemoteOllamaFailure("PEER_OFFLINE")
        var conn: Connection? = null
        try {
            val (openedConn, pathType) = connectPeerRpc(peer)
            conn = openedConn
            val bi = openedConn.openBi()
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "ollama_unload_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", UUID.randomUUID().toString())
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()
            val resp = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS * 2) {
                readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
            }
            if (!resp.optBoolean("ok", false)) {
                throw RemoteOllamaFailure(resp.optString("errorCode", "service_error"))
            }
            val ollama = resp.optJSONObject("status")
            val snap = AndroidPeerStatusSnapshot(
                online = true,
                pathType = pathType,
                serverDeviceName = peer.deviceName,
                remoteOllamaCapable = true,
                ollamaState = ollama?.optString("state")?.ifEmpty { "unloaded" } ?: "unloaded",
                ollamaPinOwner = ollama?.optString("pinOwner")?.ifEmpty { "none" } ?: "none",
            )
            synchronized(stateLock) { lastPeerStatus = snap }
            return snap
        } catch (ex: RemoteOllamaFailure) {
            throw ex
        } catch (_: Throwable) {
            throw RemoteOllamaFailure("PEER_OFFLINE")
        } finally {
            try { conn?.close(0L, "done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    suspend fun streamRemoteOllamaTranslation(
        requestId: String,
        text: String,
        endpointId: String? = null,
        onDelta: (String) -> Unit,
    ): String {
        val peer = (if (endpointId != null) store.getPairedPeer(endpointId) else primaryDesktopPeer())
            ?: throw RemoteOllamaFailure("PEER_OFFLINE")
        var conn: Connection? = null
        var bi: BiStream? = null
        try {
            val (openedConn, _) = connectPeerRpc(peer)
            conn = openedConn
            val stream = openedConn.openBi()
            bi = stream
            writeFrame(
                stream,
                JSONObject().apply {
                    put("type", "ollama_translate_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", requestId)
                    put("text", text)
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            stream.send().finish()

            val sb = StringBuilder()
            val deadlineMs = System.currentTimeMillis() + PeerProtocolLimits.TRANSLATE_TIMEOUT_MS
            while (true) {
                val remaining = deadlineMs - System.currentTimeMillis()
                if (remaining <= 0L) throw RemoteOllamaFailure("timeout")
                val frame = withTimeout(minOf(remaining, PeerProtocolLimits.TRANSLATE_IDLE_CHUNK_TIMEOUT_MS)) {
                    readFrameJson(stream, PeerProtocolLimits.MAX_DELTA_FRAME_BYTES)
                }
                when (frame.optString("type")) {
                    "ollama_translate_delta" -> {
                        val delta = frame.optString("delta")
                        if (delta.isNotEmpty()) {
                            if (sb.length + delta.length > PeerProtocolLimits.MAX_STREAM_OUTPUT_CHARS) {
                                throw RemoteOllamaFailure("invalid_output")
                            }
                            sb.append(delta)
                            onDelta(delta)
                        }
                    }
                    "ollama_translate_done" -> {
                        val finalText = sb.toString().trim()
                        if (finalText.isEmpty()) throw RemoteOllamaFailure("invalid_output")
                        return finalText
                    }
                    "ollama_translate_error" -> {
                        throw RemoteOllamaFailure(frame.optString("code", "service_error"))
                    }
                    else -> throw RemoteOllamaFailure("invalid_output")
                }
            }
        } catch (ex: CancellationException) {
            try { bi?.recv()?.stop(1uL) } catch (_: Throwable) {}
            throw ex
        } catch (ex: RemoteOllamaFailure) {
            throw ex
        } catch (_: Throwable) {
            throw RemoteOllamaFailure("PEER_OFFLINE")
        } finally {
            try { conn?.close(0L, "done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    // --- Remote Anki RPCs (with offline local queue fallback) ---

    private fun pendingAnkiArrayJson(): JSONArray = JSONArray().apply {
        store.listPendingAnkiWords().forEach { item ->
            put(JSONObject().apply {
                put("id", item.id)
                put("word", item.word)
                if (item.context != null) put("context", item.context) else put("context", JSONObject.NULL)
                if (item.notes != null) put("notes", item.notes) else put("notes", JSONObject.NULL)
                if (item.deckId != null) put("deckId", item.deckId) else put("deckId", JSONObject.NULL)
                put("createdAtMs", item.createdAtMs)
                if (item.lastError != null) put("lastError", item.lastError) else put("lastError", JSONObject.NULL)
            })
        }
    }

    private fun loadCachedAnkiProfiles(): Pair<String?, JSONArray> {
        val raw = store.readCachedAnkiProfilesJson() ?: return Pair(null, JSONArray())
        return try {
            val obj = JSONObject(raw)
            val active = if (obj.isNull("activeDeckId")) null else obj.optString("activeDeckId").ifEmpty { null }
            val profiles = obj.optJSONArray("profiles") ?: JSONArray()
            Pair(active, profiles)
        } catch (_: Throwable) {
            Pair(null, JSONArray())
        }
    }

    private fun buildOfflineAnkiStatusJson(hostDisabled: Boolean = false): JSONObject {
        val (activeDeckId, cachedProfiles) = loadCachedAnkiProfiles()
        return JSONObject().apply {
            put("paired", hasPairedPeers())
            put("online", false)
            put("remoteAnkiCapable", false)
            put("hostDisabled", hostDisabled)
            if (activeDeckId != null) put("activeDeckId", activeDeckId) else put("activeDeckId", JSONObject.NULL)
            put("profiles", cachedProfiles)
            put("jobs", JSONArray())
            put("pending", pendingAnkiArrayJson())
        }
    }

    private suspend fun sendAnkiSubmitOnConnection(
        conn: Connection,
        idempotencyKey: String,
        word: String,
        context: String?,
        notes: String?,
        deckId: String?,
    ): JSONObject {
        val bi = conn.openBi()
        writeFrame(
            bi,
            JSONObject().apply {
                put("type", "anki_submit_request")
                put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                put("requestId", UUID.randomUUID().toString())
                put("idempotencyKey", idempotencyKey)
                put("word", word)
                if (!context.isNullOrBlank()) put("context", context.trim().take(6000))
                if (!notes.isNullOrBlank()) put("notes", notes.trim().take(2000))
                if (!deckId.isNullOrBlank()) put("deckId", deckId.trim().take(100))
                put("source", "Leaf Android")
            },
            PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
        )
        bi.send().finish()
        val resp = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS * 2) {
            readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
        }
        if (resp.optString("type") != "anki_submit_response") {
            throw RemoteOllamaFailure("INVALID_RESPONSE")
        }
        return resp
    }

    private suspend fun flushPendingAnkiOnConnection(conn: Connection) {
        val items = store.listPendingAnkiWords()
        for (item in items) {
            val resp = sendAnkiSubmitOnConnection(conn, item.id, item.word, item.context, item.notes, item.deckId)
            if (resp.optBoolean("ok", false)) {
                store.removePendingAnkiWord(item.id)
            } else {
                val errCode = resp.optString("errorCode", "SERVICE_ERROR")
                val errMsg = resp.optString("errorMessage").ifEmpty { errCode }
                store.updatePendingAnkiWordError(item.id, errMsg)
                if (errCode == "HOST_DISABLED" || errCode == "NO_ACTIVE_DECK") break
            }
        }
    }

    suspend fun getAnkiStatus(endpointId: String? = null): JSONObject {
        val peer = if (endpointId != null) store.getPairedPeer(endpointId) else primaryDesktopPeer()
        if (peer == null) return buildOfflineAnkiStatusJson(false)

        var conn: Connection? = null
        try {
            val (openedConn, _) = connectPeerRpc(peer)
            conn = openedConn
            try {
                flushPendingAnkiOnConnection(openedConn)
            } catch (_: Throwable) {
                // Continue fetching status even if a pending word failed.
            }
            val bi = openedConn.openBi()
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "anki_status_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", UUID.randomUUID().toString())
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()
            val resp = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS * 2) {
                readFrameJson(bi, PeerProtocolLimits.MAX_SYNC_FRAME_BYTES)
            }
            if (resp.optString("type") != "anki_status_response") {
                return buildOfflineAnkiStatusJson(false)
            }
            if (!resp.optBoolean("ok", false)) {
                val disabled = resp.optString("errorCode") == "HOST_DISABLED"
                val (cachedActive, cachedProfiles) = loadCachedAnkiProfiles()
                return JSONObject().apply {
                    put("paired", true)
                    put("online", true)
                    put("remoteAnkiCapable", false)
                    put("hostDisabled", disabled)
                    if (cachedActive != null) put("activeDeckId", cachedActive) else put("activeDeckId", JSONObject.NULL)
                    put("profiles", cachedProfiles)
                    put("jobs", JSONArray())
                    put("pending", pendingAnkiArrayJson())
                }
            }
            val activeDeckId = if (resp.isNull("activeDeckId")) null else resp.optString("activeDeckId").ifEmpty { null }
            val profiles = resp.optJSONArray("profiles") ?: JSONArray()
            val jobs = resp.optJSONArray("jobs") ?: JSONArray()
            store.saveCachedAnkiProfilesJson(
                JSONObject().apply {
                    if (activeDeckId != null) put("activeDeckId", activeDeckId) else put("activeDeckId", JSONObject.NULL)
                    put("profiles", profiles)
                }.toString(),
            )
            return JSONObject().apply {
                put("paired", true)
                put("online", true)
                put("remoteAnkiCapable", true)
                put("hostDisabled", false)
                if (activeDeckId != null) put("activeDeckId", activeDeckId) else put("activeDeckId", JSONObject.NULL)
                put("profiles", profiles)
                put("jobs", jobs)
                put("pending", pendingAnkiArrayJson())
            }
        } catch (_: Throwable) {
            return buildOfflineAnkiStatusJson(false)
        } finally {
            try { conn?.close(0L, "done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    suspend fun submitAnkiWord(
        word: String,
        context: String?,
        notes: String?,
        deckId: String?,
        requestId: String?,
    ): JSONObject {
        val cleanWord = word.trim()
        if (cleanWord.isEmpty() || cleanWord.length > 300) {
            throw IllegalArgumentException("Invalid word")
        }
        val cleanContext = context?.trim()?.take(6000)?.ifEmpty { null }
        val cleanNotes = notes?.trim()?.take(2000)?.ifEmpty { null }
        val cleanDeckId = deckId?.trim()?.take(100)?.ifEmpty { null }
        val idempotencyKey = (requestId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }) ?: UUID.randomUUID().toString()

        val peer = primaryDesktopPeer()
        if (peer != null) {
            var conn: Connection? = null
            try {
                val (openedConn, _) = connectPeerRpc(peer)
                conn = openedConn
                val resp = sendAnkiSubmitOnConnection(openedConn, idempotencyKey, cleanWord, cleanContext, cleanNotes, cleanDeckId)
                if (resp.optBoolean("ok", false)) {
                    store.removePendingAnkiWord(idempotencyKey)
                    return JSONObject().apply {
                        put("ok", true)
                        put("queuedLocally", false)
                        resp.optJSONObject("job")?.let { put("job", it) }
                    }
                }
                return JSONObject().apply {
                    put("ok", false)
                    put("queuedLocally", false)
                    put("errorCode", resp.optString("errorCode", "SERVICE_ERROR"))
                    resp.optString("errorMessage").takeIf { it.isNotEmpty() }?.let { put("errorMessage", it) }
                }
            } catch (_: Throwable) {
                // Peer is offline or unreachable; fall through to durable local offline queue.
            } finally {
                try { conn?.close(0L, "done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
            }
        }

        val pending = AndroidPendingAnkiWord(
            id = idempotencyKey,
            word = cleanWord,
            context = cleanContext,
            notes = cleanNotes,
            deckId = cleanDeckId,
            createdAtMs = System.currentTimeMillis(),
            lastError = null,
        )
        store.enqueuePendingAnkiWord(pending)
        return JSONObject().apply {
            put("ok", true)
            put("queuedLocally", true)
            put("pendingItem", JSONObject().apply {
                put("id", pending.id)
                put("word", pending.word)
                if (pending.context != null) put("context", pending.context) else put("context", JSONObject.NULL)
                if (pending.notes != null) put("notes", pending.notes) else put("notes", JSONObject.NULL)
                if (pending.deckId != null) put("deckId", pending.deckId) else put("deckId", JSONObject.NULL)
                put("createdAtMs", pending.createdAtMs)
                put("lastError", JSONObject.NULL)
            })
        }
    }

    suspend fun retryAnkiJob(jobId: String): JSONObject {
        val peer = primaryDesktopPeer() ?: throw RemoteOllamaFailure("PEER_OFFLINE")
        var conn: Connection? = null
        try {
            val (openedConn, _) = connectPeerRpc(peer)
            conn = openedConn
            val bi = openedConn.openBi()
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "anki_retry_request")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", UUID.randomUUID().toString())
                    put("jobId", jobId)
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()
            val resp = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS * 2) {
                readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
            }
            if (resp.optString("type") != "anki_retry_response") {
                throw RemoteOllamaFailure("INVALID_RESPONSE")
            }
            return JSONObject().apply {
                put("ok", resp.optBoolean("ok", false))
                resp.optJSONObject("job")?.let { put("job", it) }
                resp.optString("errorCode").takeIf { it.isNotEmpty() }?.let { put("errorCode", it) }
                resp.optString("errorMessage").takeIf { it.isNotEmpty() }?.let { put("errorMessage", it) }
            }
        } catch (ex: RemoteOllamaFailure) {
            throw ex
        } catch (_: Throwable) {
            throw RemoteOllamaFailure("PEER_OFFLINE")
        } finally {
            try { conn?.close(0L, "done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    fun deletePendingAnkiWord(id: String): JSONObject {
        store.removePendingAnkiWord(id)
        return buildOfflineAnkiStatusJson(false)
    }

    // --- Sync reconciliation (mirrors src/shared/peer-sync.ts) ---

    private fun reconcileIncomingSync(
        localBooks: List<LibraryBookRecord>,
        remoteBooks: List<JSONObject>,
        remoteSettings: JSONObject?,
        remoteCredentials: JSONArray?,
        serverNowMs: Long,
        allowClockSkewOverride: Boolean,
    ) {
        val localNowMs = System.currentTimeMillis()
        val skewMs = abs(serverNowMs - localNowMs)
        val skewBlocked = skewMs > PeerProtocolLimits.CLOCK_SKEW_THRESHOLD_MS && !allowClockSkewOverride

        val localByHash = localBooks.associateBy { it.contentSha256() }
        val localByPkg = localBooks.filter { it.packageIdHint() != null }.groupBy { it.packageIdHint()!! }
        val remotePkgCounts = mutableMapOf<String, Int>()
        remoteBooks.forEach { rb ->
            val pkg = rb.optString("packageId").ifEmpty { null }
            if (pkg != null) remotePkgCounts[pkg] = (remotePkgCounts[pkg] ?: 0) + 1
        }

        val nextFresh = mutableListOf<AndroidPendingFreshImport>()
        val nextLegacy = mutableListOf<AndroidPendingLegacyConflict>()
        val nextEditions = mutableListOf<AndroidPendingEditionCandidate>()
        val nextActive = mutableListOf<AndroidPendingActiveUpdate>()
        var skipped = 0

        for (remote in remoteBooks) {
            val hash = remote.optString("contentHash")
            val local = localByHash[hash]
            val remoteLocObj = remote.optJSONObject("location")
            val remoteLocJson = remoteLocObj?.toString()
            val remoteProgress = remote.optDouble("overallProgress", 0.0).coerceIn(0.0, 1.0)
            val remoteLastOpened = remote.optLong("lastOpenedAt", 0L).coerceAtLeast(0L)
            val remotePosUpdatedAt = remote.optLong("positionUpdatedAt", 0L).coerceAtLeast(0L)
            val remotePosUpdatedBy = if (remote.isNull("positionUpdatedBy")) null else remote.optString("positionUpdatedBy").ifEmpty { null }
            val remoteInit = remote.optBoolean("positionSyncInitialized", false)

            if (local == null) {
                val pkg = remote.optString("packageId").ifEmpty { null }
                if (pkg != null && remoteLocObj != null && remoteInit && remotePkgCounts[pkg] == 1) {
                    val localMatches = localByPkg[pkg]
                    if (localMatches != null && localMatches.size == 1) {
                        val portable = JSONObject(remoteLocObj.toString()).apply { remove("cfi") }
                        nextEditions.add(
                            AndroidPendingEditionCandidate(
                                localBookId = localMatches[0].bookId(),
                                localTitle = localMatches[0].title(),
                                packageId = pkg,
                                remoteProgress = remoteProgress,
                                portableLocatorJson = portable.toString(),
                                remotePositionUpdatedAtMs = remotePosUpdatedAt,
                                remotePositionUpdatedBy = remotePosUpdatedBy,
                                remoteLastOpenedAtMs = remoteLastOpened,
                            ),
                        )
                        continue
                    }
                }
                skipped += 1
                continue
            }

            // Confirmed-deletion / fresh-import 0% protection
            if (!local.positionSyncInitialized() && local.locatorJson() == null) {
                if (remoteInit && (remoteLocJson != null || remoteProgress > PROGRESS_EPSILON)) {
                    nextFresh.add(
                        AndroidPendingFreshImport(
                            bookId = local.bookId(),
                            contentHash = hash,
                            title = local.title(),
                            remoteProgress = remoteProgress,
                            remoteLocatorJson = remoteLocJson,
                            remotePositionUpdatedAtMs = remotePosUpdatedAt,
                            remotePositionUpdatedBy = remotePosUpdatedBy,
                            remoteLastOpenedAtMs = remoteLastOpened,
                        ),
                    )
                }
                continue
            }

            if (!remoteInit) continue

            val positionsDiffer = abs(local.progress() - remoteProgress) > PROGRESS_EPSILON ||
                LibraryBookRecord.isMeaningfulPositionChange(local.locatorJson(), local.progress(), remoteLocJson, remoteProgress)

            // First-sync legacy conflict protection
            if (local.positionUpdatedBy() == null && remotePosUpdatedBy == null && positionsDiffer) {
                nextLegacy.add(
                    AndroidPendingLegacyConflict(
                        bookId = local.bookId(),
                        contentHash = hash,
                        title = local.title(),
                        localProgress = local.progress(),
                        remoteProgress = remoteProgress,
                        remoteLocatorJson = remoteLocJson,
                        remotePositionUpdatedAtMs = remotePosUpdatedAt,
                        remoteLastOpenedAtMs = remoteLastOpened,
                    ),
                )
                continue
            }

            if (skewBlocked) continue

            val remoteWins = compareLww(
                remotePosUpdatedAt,
                remotePosUpdatedBy,
                local.positionUpdatedAtEpochMs(),
                local.positionUpdatedBy(),
            ) > 0
            if (remoteWins && positionsDiffer) {
                val mergedLastOpened = maxOf(local.lastOpenedAtEpochMs(), remoteLastOpened)
                if (libraryService.activeSessionCountForBook(local.bookId()) > 0) {
                    nextActive.add(
                        AndroidPendingActiveUpdate(
                            bookId = local.bookId(),
                            title = local.title(),
                            locatorJson = remoteLocJson,
                            overallProgress = remoteProgress,
                            positionUpdatedAtMs = remotePosUpdatedAt,
                            positionUpdatedBy = remotePosUpdatedBy,
                            mergedLastOpenedAtMs = mergedLastOpened,
                        ),
                    )
                } else {
                    libraryService.applySyncedLocator(
                        local.bookId(),
                        remoteLocJson,
                        remoteProgress,
                        remotePosUpdatedAt,
                        remotePosUpdatedBy,
                        mergedLastOpened,
                        localNowMs,
                    )
                }
            }
        }

        if (!skewBlocked && remoteSettings != null) {
            val localSettings = libraryService.getSettings().value()
            val remoteUpdatedAt = remoteSettings.optLong("updatedAt", 0L).coerceAtLeast(0L)
            val remoteUpdatedBy = if (remoteSettings.isNull("updatedBy")) null else remoteSettings.optString("updatedBy").ifEmpty { null }
            val localUntouched = localSettings.updatedBy() == null && localSettings.updatedAtEpochMs() == 0L
            val remoteEdited = remoteUpdatedBy != null || remoteUpdatedAt > 0L
            val remoteWins = (localUntouched && remoteEdited) ||
                compareLww(remoteUpdatedAt, remoteUpdatedBy, localSettings.updatedAtEpochMs(), localSettings.updatedBy()) > 0
            if (remoteWins) {
                val mode = remoteSettings.optString("mode", localSettings.mode())
                val pageLayout = remoteSettings.optString("pageLayout", localSettings.pageLayout())
                val preferredFont = remoteSettings.optString("preferredFontFamily", DEFAULT_FONT_FAMILY)
                val appearanceObj = remoteSettings.optJSONObject("appearance")
                val installedFonts = fontCatalogManager.listFonts().value()
                val fontInstalled = installedFonts.any { it.installed() && it.familyName() == preferredFont }
                val effectiveFont = if (fontInstalled) preferredFont else DEFAULT_FONT_FAMILY
                val nextAppearanceJson = appearanceObj?.let {
                    JSONObject(it.toString()).put("fontFamily", effectiveFont).toString()
                }
                libraryService.saveSettings(
                    mode,
                    pageLayout,
                    nextAppearanceJson,
                    remoteUpdatedAt,
                    remoteUpdatedBy,
                    preferredFont,
                )
            }
        }

        if (!skewBlocked && remoteCredentials != null) {
            for (i in 0 until remoteCredentials.length()) {
                val obj = remoteCredentials.getJSONObject(i)
                val avail = obj.optJSONObject("availability")
                val wire = SyncedCredentialWire(
                    provider = obj.getString("provider"),
                    versionId = obj.getString("versionId"),
                    updatedAtMs = obj.getLong("updatedAt"),
                    updatedBy = obj.getString("updatedBy"),
                    tombstone = obj.optBoolean("tombstone", false),
                    configurationJson = obj.optJSONObject("configuration"),
                    availabilityState = avail?.optString("state")?.ifEmpty { null },
                    availabilityResetAt = if (avail != null && avail.has("resetAt") && !avail.isNull("resetAt")) avail.optLong("resetAt") else null,
                )
                credentialCallbacks.applySyncedCredential(wire)
            }
        }

        synchronized(stateLock) {
            freshImportPrompts.clear()
            freshImportPrompts.addAll(nextFresh)
            legacyConflicts.clear()
            legacyConflicts.addAll(nextLegacy)
            editionCandidates.clear()
            editionCandidates.addAll(nextEditions)
            activeSessionUpdates.clear()
            activeSessionUpdates.addAll(nextActive)
            lastSyncAtMs = localNowMs
            lastSyncSkippedCount = skipped
            lastClockSkewMs = if (skewBlocked) skewMs else null
        }
    }

    private fun buildLocalBookEntryJson(book: LibraryBookRecord): JSONObject =
        JSONObject().apply {
            put("contentHash", book.contentSha256())
            book.packageIdHint()?.takeIf { it.isNotEmpty() }?.let { put("packageId", it) }
            put("title", book.title())
            val loc = book.locatorJson()
            if (loc != null) put("location", JSONObject(loc)) else put("location", JSONObject.NULL)
            put("overallProgress", book.progress())
            put("lastOpenedAt", book.lastOpenedAtEpochMs())
            put("positionUpdatedAt", book.positionUpdatedAtEpochMs())
            if (book.positionUpdatedBy() != null) put("positionUpdatedBy", book.positionUpdatedBy()) else put("positionUpdatedBy", JSONObject.NULL)
            put("positionSyncInitialized", book.positionSyncInitialized())
        }

    private fun buildLocalSettingsBundleJson(settings: org.leafreader.android.core.model.AppSettingsRecord): JSONObject {
        val appearance = if (settings.appearanceJson() != null) {
            JSONObject(settings.appearanceJson()!!)
        } else {
            JSONObject().apply {
                put("theme", "system")
                put("fontSize", 18)
                put("margin", 48)
                put("lineHeight", 1.55)
                put("paragraphSpacing", 0.75)
                put("fontFamily", DEFAULT_FONT_FAMILY)
            }
        }
        val preferredFont = settings.preferredFontFamily()
            ?: appearance.optString("fontFamily", DEFAULT_FONT_FAMILY)
        return JSONObject().apply {
            put("mode", settings.mode())
            put("pageLayout", settings.pageLayout())
            put("appearance", appearance)
            put("preferredFontFamily", preferredFont)
            put("updatedAt", settings.updatedAtEpochMs())
            if (settings.updatedBy() != null) put("updatedBy", settings.updatedBy()) else put("updatedBy", JSONObject.NULL)
        }
    }

    private fun credentialWireToJson(wire: SyncedCredentialWire): JSONObject =
        JSONObject().apply {
            put("provider", wire.provider)
            put("versionId", wire.versionId)
            put("updatedAt", wire.updatedAtMs)
            put("updatedBy", wire.updatedBy)
            put("tombstone", wire.tombstone)
            if (!wire.tombstone && wire.configurationJson != null) {
                put("configuration", wire.configurationJson)
            }
            if (wire.availabilityState != null) {
                put("availability", JSONObject().apply {
                    put("state", wire.availabilityState)
                    wire.availabilityResetAt?.let { put("resetAt", it) }
                })
            }
        }

    private suspend fun connectPeerRpc(peer: AndroidPairedPeer): Pair<Connection, String> {
        val ep = ensureEndpoint()
        val remoteId = EndpointId.fromString(peer.endpointId)
        var usedRelayHint: String? = peer.relayUrlHint
        val conn = try {
            val addr = EndpointAddr(remoteId, peer.relayUrlHint, emptyList())
            withTimeout(PeerProtocolLimits.CONNECT_TIMEOUT_MS) {
                ep.connect(addr, PeerProtocolLimits.ALPN_RPC.toByteArray(Charsets.UTF_8))
            }
        } catch (firstErr: Throwable) {
            // If a saved relay hint became stale (e.g., after VPN toggle or desktop restart), retry via n0 DNS lookup.
            if (peer.relayUrlHint == null) throw firstErr
            android.util.Log.w("LeafPeer", "connectPeerRpc with relay hint failed (${firstErr.javaClass.simpleName}); retrying via DNS discovery")
            usedRelayHint = null
            val fallbackAddr = EndpointAddr(remoteId, null, emptyList())
            withTimeout(PeerProtocolLimits.CONNECT_TIMEOUT_MS) {
                ep.connect(fallbackAddr, PeerProtocolLimits.ALPN_RPC.toByteArray(Charsets.UTF_8))
            }
        }
        if (conn.remoteId().toString() != peer.endpointId) {
            conn.close(401L, "endpoint_mismatch".toByteArray(Charsets.UTF_8))
            throw RemoteOllamaFailure("UNAUTHORIZED")
        }
        val paths = try { conn.paths() } catch (_: Throwable) { emptyList() }
        val isDirect = paths.any { it.isSelected && it.isIp }
        val pathType = if (isDirect) "direct" else "relayed"
        store.updatePeerLastSeen(peer.endpointId, System.currentTimeMillis(), usedRelayHint)
        return Pair(conn, pathType)
    }

    private suspend fun ensureEndpoint(): Endpoint = endpointMutex.withLock {
        val existing = endpoint
        if (existing != null) return existing
        ensureIrohRuntimeInitialized()
        val identity = try {
            store.getOrCreateIdentity()
        } catch (ex: PeerIdentityUnreadableException) {
            identityUnreadable = true
            throw ex
        }
        identityUnreadable = false
        val prefs = store.getPreferences()
        val builder = EndpointBuilder()
        builder.applyN0()
        builder.secretKey(identity.secretKeyBytes)
        identity.secretKeyBytes.fill(0)
        builder.alpns(
            listOf(
                PeerProtocolLimits.ALPN_PAIR.toByteArray(Charsets.UTF_8),
                PeerProtocolLimits.ALPN_RPC.toByteArray(Charsets.UTF_8),
            ),
        )
        if (!prefs.customRelayUrl.isNullOrBlank()) {
            builder.relayMode(RelayMode.customFromUrls(listOf(prefs.customRelayUrl)))
        }
        val ep = builder.bind()
        // Wait briefly for the home relay / DNS stack to come online after cold bind or app resume.
        withTimeoutOrNull(3_000L) {
            try { ep.online() } catch (_: Throwable) {}
        }
        endpoint = ep
        localEndpointId = ep.id().toString()
        startAcceptLoop(ep)
        ep
    }

    private suspend fun shutdownEndpoint() = endpointMutex.withLock {
        val loop = acceptLoopJob
        acceptLoopJob = null
        loop?.cancel()
        val ep = endpoint ?: return
        endpoint = null
        try {
            ep.shutdown()
        } catch (_: Throwable) {
        }
    }

    private fun startAcceptLoop(ep: Endpoint) {
        acceptLoopJob?.cancel()
        acceptLoopJob = scope.launch {
            try {
                while (!destroyed && endpoint === ep && !ep.isClosed()) {
                    val incoming = ep.acceptNext() ?: break
                    launch { handleIncomingConnection(incoming) }
                }
            } catch (_: Throwable) {
                // Endpoint closed or cancelled
            }
        }
    }

    private suspend fun handleIncomingConnection(incoming: Incoming) {
        var conn: Connection? = null
        try {
            val accepting = incoming.accept()
            val alpn = accepting.alpn().toString(Charsets.UTF_8)
            conn = accepting.connect()
            val remoteEndpointId = conn.remoteId().toString()
            when (alpn) {
                PeerProtocolLimits.ALPN_PAIR -> handleIncomingPairingConnection(conn, remoteEndpointId)
                PeerProtocolLimits.ALPN_RPC -> handleIncomingRpcConnection(conn, remoteEndpointId)
                else -> conn.close(400L, "unknown_alpn".toByteArray(Charsets.UTF_8))
            }
        } catch (_: Throwable) {
            try { conn?.close(500L, "handshake_error".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    private suspend fun handleIncomingPairingConnection(conn: Connection, remoteEndpointId: String) {
        val active = synchronized(stateLock) { hostedPairing }
        suspend fun rejectAndClose(code: String) {
            try {
                val bi = withTimeout(2_000L) { conn.acceptBi() }
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "pair_reject")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("code", code)
                    },
                    PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                )
                bi.send().finish()
            } catch (_: Throwable) {}
            try { conn.close(403L, code.toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }

        if (active == null) {
            rejectAndClose("PAIRING_CLOSED")
            return
        }
        if (System.currentTimeMillis() > active.expiresAtMs) {
            cancelPairing()
            rejectAndClose("PAIRING_EXPIRED")
            return
        }
        if (active.failedAttempts >= PeerProtocolLimits.PAIRING_MAX_FAILED_ATTEMPTS) {
            cancelPairing()
            rejectAndClose("PAIRING_RATE_LIMITED")
            return
        }
        if (active.inFlight) {
            rejectAndClose("PAIRING_BUSY")
            return
        }

        active.inFlight = true
        try {
            val bi = conn.acceptBi()
            val initMsg = withTimeout(PeerProtocolLimits.STATUS_TIMEOUT_MS * 2) {
                readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
            }
            if (initMsg.optString("type") != "pair_init" || initMsg.optInt("protocolVersion", -1) != PeerProtocolLimits.PROTOCOL_VERSION) {
                active.failedAttempts += 1
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "pair_reject")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("code", "PROTOCOL_MISMATCH")
                    },
                    PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                )
                bi.send().finish()
                return
            }
            val myEndpointId = localEndpointId ?: throw IllegalStateException("Missing localEndpointId")
            val expectedInitProof = PairingCrypto.computeInitiatorProof(active.secret, remoteEndpointId, myEndpointId)
            if (!PairingCrypto.verifyHexProofConstantTime(expectedInitProof, initMsg.optString("initiatorProof"))) {
                active.failedAttempts += 1
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "pair_reject")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("code", "PAIRING_INVALID_PROOF")
                    },
                    PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                )
                bi.send().finish()
                return
            }

            val peerDeviceId = initMsg.getString("deviceId")
            val peerDeviceName = initMsg.getString("deviceName").trim().take(80).ifEmpty { "Leaf Device" }
            val peerPlatform = initMsg.optString("platform", "android")
            val responderProof = PairingCrypto.computeResponderProof(active.secret, myEndpointId, remoteEndpointId)
            val prefs = store.getPreferences()

            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "pair_challenge")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("deviceId", store.getOrCreateDeviceId())
                    put("deviceName", prefs.deviceName)
                    put("platform", "android")
                    put("responderProof", responderProof)
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )

            val sas = PairingCrypto.derivePairingSas(active.secret, remoteEndpointId, myEndpointId)
            val confirmDeferred = CompletableDeferred<Boolean>()
            synchronized(stateLock) {
                active.confirmDeferred = confirmDeferred
                pairingUiState = AndroidPairingUiState(
                    state = "awaiting_confirmation",
                    sas = sas,
                    peerDeviceName = peerDeviceName,
                    peerPlatform = peerPlatform,
                    peerEndpointId = remoteEndpointId,
                    expiresAtMs = active.expiresAtMs,
                )
            }

            val localAccepted = withTimeout(PeerProtocolLimits.PAIRING_TTL_MS) { confirmDeferred.await() }
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "pair_confirm")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("accepted", localAccepted)
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()

            val remoteConfirm = try {
                withTimeout(PeerProtocolLimits.PAIRING_TTL_MS) {
                    readFrameJson(bi, PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES)
                }
            } catch (_: Throwable) {
                null
            }
            val remoteAccepted = remoteConfirm?.optString("type") == "pair_confirm" &&
                remoteConfirm.optBoolean("accepted", false)

            if (localAccepted && remoteAccepted && synchronized(stateLock) { hostedPairing === active }) {
                val now = System.currentTimeMillis()
                store.upsertPairedPeer(
                    AndroidPairedPeer(
                        endpointId = remoteEndpointId,
                        deviceId = peerDeviceId,
                        deviceName = peerDeviceName,
                        platform = peerPlatform,
                        relayUrlHint = null,
                        pairedAtMs = now,
                        lastSeenAtMs = now,
                        credentialSyncEnabled = false,
                    ),
                )
                if (!prefs.librarySyncEnabled) {
                    store.savePreferences(prefs.copy(librarySyncEnabled = true))
                }
                active.expiryJob?.cancel()
                active.secret.fill(0)
                synchronized(stateLock) {
                    hostedPairing = null
                    pairingUiState = AndroidPairingUiState(
                        state = "completed",
                        peerDeviceName = peerDeviceName,
                        peerPlatform = peerPlatform,
                        peerEndpointId = remoteEndpointId,
                    )
                }
            } else {
                synchronized(stateLock) {
                    if (hostedPairing === active) hostedPairing = null
                    pairingUiState = AndroidPairingUiState("failed", reason = "PAIRING_REJECTED")
                }
                active.expiryJob?.cancel()
                active.secret.fill(0)
            }
        } catch (_: Throwable) {
            active.inFlight = false
        } finally {
            active.inFlight = false
            try { conn.close(0L, "pair_done".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
        }
    }

    private suspend fun handleIncomingRpcConnection(conn: Connection, remoteEndpointId: String) {
        // Authenticate TLS EndpointId BEFORE reading any stream bytes.
        if (store.getPairedPeer(remoteEndpointId) == null) {
            try { conn.close(401L, "unauthorized".toByteArray(Charsets.UTF_8)) } catch (_: Throwable) {}
            return
        }
        store.updatePeerLastSeen(remoteEndpointId, System.currentTimeMillis())

        try {
            while (!destroyed && store.getPairedPeer(remoteEndpointId) != null) {
                val bi = conn.acceptBi()
                val allowed = synchronized(stateLock) {
                    val count = activeStreamsByPeer[remoteEndpointId] ?: 0
                    if (count >= PeerProtocolLimits.MAX_CONCURRENT_STREAMS_PER_PEER) {
                        false
                    } else {
                        activeStreamsByPeer[remoteEndpointId] = count + 1
                        true
                    }
                }
                if (!allowed) {
                    sendIncomingRpcError(bi, null, "RATE_LIMITED")
                    continue
                }
                scope.launch {
                    try {
                        handleIncomingRpcStream(remoteEndpointId, bi)
                    } finally {
                        synchronized(stateLock) {
                            val remaining = (activeStreamsByPeer[remoteEndpointId] ?: 1) - 1
                            if (remaining <= 0) activeStreamsByPeer.remove(remoteEndpointId)
                            else activeStreamsByPeer[remoteEndpointId] = remaining
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Connection closed
        }
    }

    private suspend fun handleIncomingRpcStream(remoteEndpointId: String, bi: BiStream) {
        val req = try {
            val header = bi.recv().readExact(4u)
            val length = PeerFrameCodec.parseLengthHeader(header, PeerProtocolLimits.MAX_SYNC_FRAME_BYTES)
            val body = bi.recv().readExact(length.toUInt())
            val text = PeerFrameCodec.decodeUtf8Payload(body, PeerProtocolLimits.MAX_SYNC_FRAME_BYTES)
            val obj = JSONObject(text)
            if (obj.optString("type") != "sync_request" && length > PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES) {
                sendIncomingRpcError(bi, null, "FRAME_TOO_LARGE")
                return
            }
            obj
        } catch (_: Throwable) {
            sendIncomingRpcError(bi, null, "INVALID_REQUEST")
            return
        }

        if (req.optInt("protocolVersion", -1) != PeerProtocolLimits.PROTOCOL_VERSION) {
            sendIncomingRpcError(bi, req.optString("requestId").ifEmpty { null }, "PROTOCOL_MISMATCH")
            return
        }

        val reqId = req.optString("requestId")
        val prefs = store.getPreferences()
        store.updatePeerLastSeen(remoteEndpointId, System.currentTimeMillis())

        when (req.optString("type")) {
            "status_request" -> {
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "status_response")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("requestId", reqId)
                        put("serverDeviceId", store.getOrCreateDeviceId())
                        put("serverDeviceName", prefs.deviceName)
                        put("serverNowMs", System.currentTimeMillis())
                        put("capabilities", JSONObject().apply {
                            put("librarySync", prefs.librarySyncEnabled)
                            put("credentialSync", prefs.librarySyncEnabled && prefs.credentialSyncEnabled)
                            put("remoteOllama", false)
                            put("remoteAnki", false)
                            put("bookTransfer", prefs.librarySyncEnabled)
                        })
                    },
                    PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                )
                bi.send().finish()
            }

            "book_catalog_request" -> {
                val senderRelay = req.optString("senderRelayUrl").ifEmpty { null }
                if (senderRelay != null && PairingTicket.isValidRelayUrl(senderRelay)) {
                    store.updatePeerLastSeen(remoteEndpointId, System.currentTimeMillis(), senderRelay)
                }
                val senderName = req.optString("senderDeviceName").ifEmpty { null }
                if (senderName != null) {
                    store.updatePeerDeviceName(remoteEndpointId, senderName)
                }
                if (!prefs.librarySyncEnabled) {
                    writeFrame(
                        bi,
                        JSONObject().apply {
                            put("type", "book_catalog_response")
                            put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                            put("requestId", reqId)
                            put("ok", false)
                            put("errorCode", "DISABLED")
                        },
                        PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                    )
                    bi.send().finish()
                    return
                }
                val allBooks = bookTransferHost.listLocalCatalogBooks()
                val startOffset = req.optString("cursor").toIntOrNull()?.coerceAtLeast(0) ?: 0
                val endOffset = minOf(startOffset + PeerProtocolLimits.MAX_CATALOG_BATCH_BOOKS, allBooks.size)
                val pageBooks = if (startOffset < allBooks.size) allBooks.subList(startOffset, endOffset) else emptyList()
                val nextCursor = if (endOffset < allBooks.size) endOffset.toString() else null

                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "book_catalog_response")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("requestId", reqId)
                        put("ok", true)
                        put("serverDeviceId", store.getOrCreateDeviceId())
                        put("serverDeviceName", prefs.deviceName)
                        put("serverPlatform", "android")
                        put("books", JSONArray().apply {
                            pageBooks.forEach { b ->
                                put(JSONObject().apply {
                                    put("contentHash", b.contentHash)
                                    put("title", b.title.take(500).ifEmpty { "Untitled book" })
                                    put("author", b.author.take(300))
                                    if (!b.packageId.isNullOrBlank()) put("packageId", b.packageId.take(500))
                                    if (b.fileSizeBytes != null && b.fileSizeBytes >= 0L) put("fileSizeBytes", b.fileSizeBytes)
                                    put("overallProgress", b.overallProgress.coerceIn(0.0, 1.0))
                                    put("lastOpenedAt", b.lastOpenedAtMs.coerceAtLeast(0L))
                                    put("available", b.available)
                                })
                            }
                        })
                        if (nextCursor != null) put("nextCursor", nextCursor)
                    },
                    PeerProtocolLimits.MAX_SYNC_FRAME_BYTES,
                )
                bi.send().finish()
            }

            "book_transfer_request" -> {
                handleIncomingBookTransferRequest(reqId, req.optString("contentHash"), bi, prefs)
            }

            "sync_request" -> {
                if (!prefs.librarySyncEnabled) {
                    sendIncomingRpcError(bi, reqId, "DISABLED")
                    return
                }
                val incomingBooksArr = req.optJSONArray("books")
                val incomingBooks = mutableListOf<JSONObject>()
                if (incomingBooksArr != null) {
                    for (i in 0 until incomingBooksArr.length()) {
                        incomingBooks.add(incomingBooksArr.getJSONObject(i))
                    }
                }
                val localBooksResult = libraryService.listBooks()
                val localBooks = if (localBooksResult.ok()) localBooksResult.value() else emptyList()
                val remoteCreds = if (prefs.credentialSyncEnabled && req.optBoolean("includeCredentials", false)) {
                    req.optJSONArray("credentials")
                } else {
                    null
                }
                reconcileIncomingSync(
                    localBooks = localBooks,
                    remoteBooks = incomingBooks,
                    remoteSettings = if (req.optBoolean("includeSettings", false)) req.optJSONObject("settings") else null,
                    remoteCredentials = remoteCreds,
                    serverNowMs = req.optLong("senderNowMs", System.currentTimeMillis()),
                    allowClockSkewOverride = false,
                )
                store.mergeSyncEntriesIntoPeerCatalog(remoteEndpointId, incomingBooks, System.currentTimeMillis())

                val updatedLocalBooks = libraryService.listBooks().let { if (it.ok()) it.value() else emptyList() }
                val startOffset = req.optString("cursor").toIntOrNull()?.coerceAtLeast(0) ?: 0
                val endOffset = minOf(startOffset + PeerProtocolLimits.MAX_SYNC_BATCH_BOOKS, updatedLocalBooks.size)
                val pageBooks = if (startOffset < updatedLocalBooks.size) updatedLocalBooks.subList(startOffset, endOffset) else emptyList()
                val nextCursor = if (endOffset < updatedLocalBooks.size) endOffset.toString() else null
                val outCreds = if (startOffset == 0 && prefs.credentialSyncEnabled && req.optBoolean("includeCredentials", false)) {
                    credentialCallbacks.exportLocalCredentials(store.getOrCreateDeviceId())
                } else {
                    null
                }
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "sync_response")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("requestId", reqId)
                        put("serverDeviceId", store.getOrCreateDeviceId())
                        put("serverNowMs", System.currentTimeMillis())
                        if (nextCursor != null) put("nextCursor", nextCursor)
                        if (startOffset == 0) {
                            put("settings", buildLocalSettingsBundleJson(libraryService.getSettings().value()))
                        }
                        put("books", JSONArray().apply {
                            pageBooks.forEach { put(buildLocalBookEntryJson(it)) }
                        })
                        if (outCreds != null) {
                            put("credentials", JSONArray().apply {
                                outCreds.forEach { put(credentialWireToJson(it)) }
                            })
                        }
                        put("capabilities", JSONObject().apply {
                            put("librarySync", prefs.librarySyncEnabled)
                            put("credentialSync", prefs.credentialSyncEnabled)
                        })
                    },
                    PeerProtocolLimits.MAX_SYNC_FRAME_BYTES,
                )
                bi.send().finish()
            }

            else -> sendIncomingRpcError(bi, reqId, "INVALID_REQUEST")
        }
    }

    private suspend fun handleIncomingBookTransferRequest(
        reqId: String,
        contentHash: String,
        bi: BiStream,
        prefs: AndroidPeerPreferences,
    ) {
        suspend fun sendTransferError(code: String) {
            try {
                writeFrame(
                    bi,
                    JSONObject().apply {
                        put("type", "book_transfer_error")
                        put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                        put("requestId", reqId)
                        put("code", code)
                    },
                    PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
                )
                bi.send().finish()
            } catch (_: Throwable) {}
        }

        if (!prefs.librarySyncEnabled) {
            sendTransferError("DISABLED")
            return
        }
        if (!contentHash.matches(Regex("^[0-9a-f]{64}$"))) {
            sendTransferError("NOT_FOUND")
            return
        }
        val verifyStream = bookTransferHost.openBookInputStream(contentHash)
        if (verifyStream == null) {
            sendTransferError("NOT_FOUND")
            return
        }
        val measuredBytes: Long
        val verifiedSha: String
        try {
            verifyStream.inputStream.use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(PeerProtocolLimits.BOOK_TRANSFER_CHUNK_BYTES)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n.toLong()
                    if (total > PeerProtocolLimits.MAX_BOOK_TRANSFER_BYTES) {
                        sendTransferError("TOO_LARGE")
                        return
                    }
                    digest.update(buf, 0, n)
                }
                measuredBytes = total
                verifiedSha = digest.digest().joinToString("") { "%02x".format(it) }
            }
        } catch (_: Throwable) {
            sendTransferError("SOURCE_UNREADABLE")
            return
        }

        if (measuredBytes <= 0L || verifiedSha != contentHash) {
            sendTransferError("SOURCE_UNREADABLE")
            return
        }

        val sendStream = bookTransferHost.openBookInputStream(contentHash)
        if (sendStream == null) {
            sendTransferError("SOURCE_UNREADABLE")
            return
        }

        try {
            val safeFileName = (sendStream.title
                .replace(Regex("[<>:\"/\\\\|?*\\x00-\\x1f]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .ifEmpty { "book-${contentHash.take(8)}" }
                .take(120)) + ".epub"
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "book_transfer_start")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    put("requestId", reqId)
                    put("contentHash", contentHash)
                    put("title", sendStream.title.take(500).ifEmpty { "Untitled book" })
                    put("author", sendStream.author.take(300))
                    if (!sendStream.packageId.isNullOrBlank()) put("packageId", sendStream.packageId.take(500))
                    put("fileSizeBytes", measuredBytes)
                    put("fileName", safeFileName)
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )

            sendStream.inputStream.use { input ->
                val buf = ByteArray(PeerProtocolLimits.BOOK_TRANSFER_CHUNK_BYTES)
                var sent = 0L
                while (sent < measuredBytes) {
                    val toRead = minOf(buf.size.toLong(), measuredBytes - sent).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) throw IllegalStateException("Unexpected EOF")
                    val slice = if (n == buf.size) buf else buf.copyOf(n)
                    bi.send().writeAll(slice)
                    sent += n.toLong()
                }
            }
            bi.send().finish()
        } catch (_: Throwable) {
            try { bi.send().reset(500uL) } catch (_: Throwable) {}
        }
    }

    private suspend fun sendIncomingRpcError(bi: BiStream, reqId: String?, code: String) {
        try {
            writeFrame(
                bi,
                JSONObject().apply {
                    put("type", "rpc_error")
                    put("protocolVersion", PeerProtocolLimits.PROTOCOL_VERSION)
                    if (reqId != null) put("requestId", reqId)
                    put("code", code)
                },
                PeerProtocolLimits.MAX_CONTROL_FRAME_BYTES,
            )
            bi.send().finish()
        } catch (_: Throwable) {}
    }

    private suspend fun writeFrame(bi: BiStream, json: JSONObject, maxBytes: Int) {
        val encoded = PeerFrameCodec.encodeUtf8Frame(json.toString(), maxBytes)
        bi.send().writeAll(encoded)
    }

    private suspend fun readFrameJson(bi: BiStream, maxBytes: Int): JSONObject {
        val header = bi.recv().readExact(4u)
        val length = PeerFrameCodec.parseLengthHeader(header, maxBytes)
        val body = bi.recv().readExact(length.toUInt())
        val text = PeerFrameCodec.decodeUtf8Payload(body, maxBytes)
        return JSONObject(text)
    }

    private fun compareLww(aAt: Long, aBy: String?, bAt: Long, bBy: String?): Int {
        if (aAt != bAt) return if (aAt > bAt) 1 else -1
        val aKey = aBy ?: ""
        val bKey = bBy ?: ""
        return aKey.compareTo(bKey)
    }
}
