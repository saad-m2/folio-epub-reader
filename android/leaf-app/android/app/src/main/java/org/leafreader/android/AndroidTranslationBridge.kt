package org.leafreader.android

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.PluginCall
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.leafreader.android.core.model.SafeErrorCode
import org.leafreader.android.peer.AndroidCredentialSyncCallbacks
import org.leafreader.android.peer.AndroidCredentialSyncMeta
import org.leafreader.android.peer.AndroidPeerClient
import org.leafreader.android.peer.RemoteOllamaFailure
import org.leafreader.android.peer.SyncedCredentialWire
import org.leafreader.android.translation.AndroidTranslationStore
import org.leafreader.translation.adapters.CloudProviderAdapter
import org.leafreader.translation.adapters.DeepLAdapter
import org.leafreader.translation.adapters.HttpsProviderTransport
import org.leafreader.translation.adapters.LaraAdapter
import org.leafreader.translation.adapters.MicrosoftTranslatorAdapter
import org.leafreader.translation.adapters.ProviderCredentials
import org.leafreader.translation.adapters.ProviderProtocolFailure
import org.leafreader.translation.adapters.ProviderRequestContext
import org.leafreader.translation.adapters.TraduckAdapter
import org.leafreader.translation.adapters.ZpkAdapter
import org.leafreader.translation.routing.AdapterTranslationResult
import org.leafreader.translation.routing.AvailabilityState
import org.leafreader.translation.routing.CloudFailureCode
import org.leafreader.translation.routing.CloudProvider
import org.leafreader.translation.routing.CloudTranslationAdapter
import org.leafreader.translation.routing.CloudTranslationCoordinator
import org.leafreader.translation.routing.CloudTranslationFailure
import org.leafreader.translation.routing.ProviderAvailability
import org.leafreader.translation.routing.TranslationProvidersSnapshot
import org.leafreader.translation.routing.TranslationRequestContext

/** Main-thread request ownership, with serialized local storage and cancellable native HTTPS / remote Iroh Ollama. */
class AndroidTranslationBridge(
    context: Context,
    private val isActiveSession: (String) -> Boolean,
    private val notifyRemoteDelta: (sessionId: String, requestId: String, delta: String) -> Unit = { _, _, _ -> },
) : AndroidCredentialSyncCallbacks {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val store = AndroidTranslationStore(appContext)
    private val transport = HttpsProviderTransport()
    private val coordinator = CloudTranslationCoordinator(
        store, CloudProvider.FIXED_ORDER.associateWith(::routingAdapter),
    )

    @Volatile private var peerClient: AndroidPeerClient? = null

    fun attachPeerClient(client: AndroidPeerClient) {
        this.peerClient = client
    }

    // Accessed on the Android main thread, except for the worker's cancellation predicate.
    private class Request(val call: PluginCall, val sessionId: String?, val requestId: String?) {
        @Volatile var cancelled = false
        lateinit var job: Job
    }
    private class Completed(val sessionId: String, val requestId: String, val text: String)
    private class Result(val payload: JSObject, val completed: Completed? = null)
    private var active: Request? = null
    private var completed: Completed? = null
    private var resumed = false
    private var destroyed = false

    fun resume() {
        resumed = true
    }

    fun pause() {
        resumed = false
        cancelActive()
    }

    fun destroy() {
        destroyed = true
        pause()
        completed = null
        scope.launch {
            try {
                store.close()
            } finally {
                scope.cancel()
                dispatcher.close()
            }
        }
    }

    fun list(call: PluginCall) = manage(call, invalidate = false) { coordinator.getProviders() }

    fun save(call: PluginCall, providerId: String, primary: String, secondary: String?) =
        manage(call) {
            val provider = CloudProvider.fromWireId(providerId)
            val snapshot = coordinator.onAccountSaved(provider) { store.save(provider, primary, secondary) }
            peerClient?.let { client ->
                client.getPeerStore().upsertCredentialSyncMeta(
                    AndroidCredentialSyncMeta(
                        provider = provider.wireId,
                        versionId = UUID.randomUUID().toString(),
                        updatedAtMs = System.currentTimeMillis(),
                        updatedBy = client.getDeviceId(),
                        tombstone = false,
                    ),
                )
            }
            snapshot
        }

    fun remove(call: PluginCall, providerId: String) =
        manage(call) {
            val provider = CloudProvider.fromWireId(providerId)
            val snapshot = coordinator.onAccountRemoved(provider)
            peerClient?.let { client ->
                client.getPeerStore().upsertCredentialSyncMeta(
                    AndroidCredentialSyncMeta(
                        provider = provider.wireId,
                        versionId = UUID.randomUUID().toString(),
                        updatedAtMs = System.currentTimeMillis(),
                        updatedBy = client.getDeviceId(),
                        tombstone = true,
                    ),
                )
            }
            snapshot
        }

    fun choose(call: PluginCall, providerId: String) =
        manage(call) {
            if (providerId == "remote_ollama") {
                val client = peerClient
                if (client == null || !client.hasPairedPeers()) {
                    throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
                }
                store.setRemoteOllamaSelected(true)
                coordinator.getProviders()
            } else {
                store.setRemoteOllamaSelected(false)
                coordinator.setCurrentProvider(CloudProvider.fromWireId(providerId))
            }
        }

    fun check(call: PluginCall, providerId: String) =
        start(call, null, null) {
            Result(coordinator.checkAvailability(CloudProvider.fromWireId(providerId)).toJson())
        }

    fun translate(call: PluginCall, sessionId: String, requestId: String, text: String) =
        start(call, sessionId, requestId) { request ->
            if (store.isRemoteOllamaSelected()) {
                val client = peerClient ?: throw RemoteOllamaFailure("PEER_OFFLINE")
                if (!client.hasPairedPeers()) throw RemoteOllamaFailure("PEER_OFFLINE")
                val finalText = client.streamRemoteOllamaTranslation(requestId, text) { delta ->
                    if (!request.cancelled && sessionIsActive(sessionId)) {
                        main.post {
                            if (!request.cancelled && resumed && sessionIsActive(sessionId)) {
                                notifyRemoteDelta(sessionId, requestId, delta)
                            }
                        }
                    }
                }
                if (request.cancelled || !sessionIsActive(sessionId)) {
                    throw CloudTranslationFailure(CloudFailureCode.CANCELLED)
                }
                val payload = JSObject().apply {
                    put("requestId", requestId)
                    put("text", finalText)
                    put("provider", "remote_ollama")
                    put("fallback", false)
                    put("snapshot", coordinator.getProviders().toJson())
                }
                Result(payload, Completed(sessionId, requestId, finalText))
            } else {
                val initial = store.getCurrent()
                val translation = coordinator.translate(text) { !request.cancelled && sessionIsActive(sessionId) }
                val payload = JSObject().apply {
                    put("requestId", requestId)
                    put("text", translation.text)
                    put("provider", translation.provider.wireId)
                    put("fallback", initial != translation.provider)
                    put("snapshot", coordinator.getProviders().toJson())
                }
                Result(payload, Completed(sessionId, requestId, translation.text))
            }
        }

    fun loadRemoteOllama(call: PluginCall) {
        main.post {
            if (!resumed || destroyed) {
                LeafBridgePlugin.resolveError(call, SafeErrorCode.MODEL_CANCELLED)
                return@post
            }
            val client = peerClient
            if (client == null || !client.hasPairedPeers()) {
                LeafBridgePlugin.resolveError(call, SafeErrorCode.PEER_OFFLINE)
                return@post
            }
            scope.launch {
                try {
                    val snap = client.loadRemoteOllama()
                    main.post {
                        if (!destroyed) {
                            LeafBridgePlugin.resolveOk(call, peerStatusToJs(snap))
                        }
                    }
                } catch (ex: RemoteOllamaFailure) {
                    main.post {
                        if (!destroyed) LeafBridgePlugin.resolveError(call, mapRemoteError(ex.code))
                    }
                } catch (_: Throwable) {
                    main.post {
                        if (!destroyed) LeafBridgePlugin.resolveError(call, SafeErrorCode.PEER_OFFLINE)
                    }
                }
            }
        }
    }

    fun unloadRemoteOllama(call: PluginCall) {
        main.post {
            if (destroyed) return@post
            cancelActive()
            val client = peerClient
            if (client == null || !client.hasPairedPeers()) {
                LeafBridgePlugin.resolveError(call, SafeErrorCode.PEER_OFFLINE)
                return@post
            }
            scope.launch {
                try {
                    val snap = client.unloadRemoteOllama()
                    main.post {
                        if (!destroyed) {
                            LeafBridgePlugin.resolveOk(call, peerStatusToJs(snap))
                        }
                    }
                } catch (ex: RemoteOllamaFailure) {
                    main.post {
                        if (!destroyed) LeafBridgePlugin.resolveError(call, mapRemoteError(ex.code))
                    }
                } catch (_: Throwable) {
                    main.post {
                        if (!destroyed) LeafBridgePlugin.resolveError(call, SafeErrorCode.PEER_OFFLINE)
                    }
                }
            }
        }
    }

    fun cancel(call: PluginCall, sessionId: String, requestId: String) {
        main.post {
            if (active?.sessionId == sessionId && active?.requestId == requestId) cancelActive()
            if (completed?.sessionId == sessionId && completed?.requestId == requestId) completed = null
            LeafBridgePlugin.resolveOk(call, JSObject())
        }
    }

    fun closeSession(sessionId: String) {
        main.post {
            if (active?.sessionId == sessionId) cancelActive()
            if (completed?.sessionId == sessionId) completed = null
        }
    }

    fun copy(call: PluginCall, sessionId: String, requestId: String) {
        main.post {
            val result = completed
            if (!resumed || result?.sessionId != sessionId || result.requestId != requestId
                || !sessionIsActive(sessionId)) {
                cloudError(call, CloudFailureCode.CANCELLED)
                return@post
            }
            try {
                val clip = ClipData.newPlainText("Leaf translation", result.text)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                appContext.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                LeafBridgePlugin.resolveOk(call, JSObject())
            } catch (_: RuntimeException) {
                cloudError(call, CloudFailureCode.SERVICE_ERROR)
            }
        }
    }

    fun copySelection(call: PluginCall, sessionId: String, text: String) {
        main.post {
            if (!resumed || destroyed || !sessionIsActive(sessionId)) {
                cloudError(call, CloudFailureCode.CANCELLED)
                return@post
            }
            try {
                val clip = ClipData.newPlainText("Leaf selection", text)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
                appContext.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                LeafBridgePlugin.resolveOk(call, JSObject())
            } catch (_: RuntimeException) {
                cloudError(call, CloudFailureCode.SERVICE_ERROR)
            }
        }
    }

    // --- AndroidCredentialSyncCallbacks ---

    override fun exportLocalCredentials(deviceId: String): List<SyncedCredentialWire> {
        val client = peerClient ?: return emptyList()
        val peerStore = client.getPeerStore()
        val out = mutableListOf<SyncedCredentialWire>()
        for (provider in CloudProvider.FIXED_ORDER) {
            val configured = store.isConfigured(provider)
            val existingMeta = peerStore.getCredentialSyncMeta(provider.wireId)
            if (configured) {
                // Never export or tombstone a provider whose local Keystore key is unreadable/invalidated!
                val creds = store.tryCredentials(provider) ?: continue
                val meta = if (existingMeta != null && !existingMeta.tombstone) {
                    existingMeta
                } else {
                    val created = AndroidCredentialSyncMeta(
                        provider = provider.wireId,
                        versionId = UUID.randomUUID().toString(),
                        updatedAtMs = System.currentTimeMillis(),
                        updatedBy = deviceId,
                        tombstone = false,
                    )
                    peerStore.upsertCredentialSyncMeta(created)
                    created
                }
                val availability = store.getAvailability(provider)
                out.add(
                    SyncedCredentialWire(
                        provider = provider.wireId,
                        versionId = meta.versionId,
                        updatedAtMs = meta.updatedAtMs,
                        updatedBy = meta.updatedBy,
                        tombstone = false,
                        configurationJson = credentialsToWireJson(creds),
                        availabilityState = availability.state.wireId,
                        availabilityResetAt = availability.resetAt,
                    ),
                )
            } else if (existingMeta != null && existingMeta.tombstone) {
                out.add(
                    SyncedCredentialWire(
                        provider = provider.wireId,
                        versionId = existingMeta.versionId,
                        updatedAtMs = existingMeta.updatedAtMs,
                        updatedBy = existingMeta.updatedBy,
                        tombstone = true,
                        configurationJson = null,
                        availabilityState = null,
                        availabilityResetAt = null,
                    ),
                )
            }
        }
        return out
    }

    override fun applySyncedCredential(item: SyncedCredentialWire) {
        val client = peerClient ?: return
        val peerStore = client.getPeerStore()
        val provider = try {
            CloudProvider.fromWireId(item.provider)
        } catch (_: Throwable) {
            return
        }
        val localMeta = peerStore.getCredentialSyncMeta(provider.wireId)
        val localConfigured = store.isConfigured(provider)

        // Same version_id: sync availability only when version_id matches.
        if (localMeta != null && localMeta.versionId == item.versionId && !localMeta.tombstone && !item.tombstone && localConfigured) {
            val remoteAvail = item.availabilityState?.let {
                ProviderAvailability(AvailabilityState.fromWireId(it), item.availabilityResetAt)
            } ?: return
            val localAvail = store.getAvailability(provider)
            if (remoteAvail.state == AvailabilityState.EXHAUSTED ||
                (localAvail.state == AvailabilityState.UNKNOWN && remoteAvail.state == AvailabilityState.AVAILABLE)
            ) {
                store.setAvailability(provider, remoteAvail)
            }
            return
        }

        val remoteWins = localMeta == null ||
            item.updatedAtMs > localMeta.updatedAtMs ||
            (item.updatedAtMs == localMeta.updatedAtMs && item.updatedBy > localMeta.updatedBy)
        if (!remoteWins) return

        if (item.tombstone) {
            coordinator.onAccountRemoved(provider)
            peerStore.upsertCredentialSyncMeta(
                AndroidCredentialSyncMeta(
                    provider = provider.wireId,
                    versionId = item.versionId,
                    updatedAtMs = item.updatedAtMs,
                    updatedBy = item.updatedBy,
                    tombstone = true,
                ),
            )
            return
        }

        val cfg = item.configurationJson ?: return
        val (primary, secondary) = extractWireCredentials(provider, cfg) ?: return
        try {
            coordinator.onAccountSaved(provider) {
                store.save(provider, primary, secondary)
            }
            peerStore.upsertCredentialSyncMeta(
                AndroidCredentialSyncMeta(
                    provider = provider.wireId,
                    versionId = item.versionId,
                    updatedAtMs = item.updatedAtMs,
                    updatedBy = item.updatedBy,
                    tombstone = false,
                ),
            )
            item.availabilityState?.let { stateStr ->
                store.setAvailability(
                    provider,
                    ProviderAvailability(AvailabilityState.fromWireId(stateStr), item.availabilityResetAt),
                )
            }
        } catch (_: Throwable) {
            // Keep remaining providers syncing cleanly
        }
    }

    override fun onLastPeerUnpaired() {
        scope.launch {
            if (store.isRemoteOllamaSelected()) {
                store.clearSelectedServiceToNone()
            }
        }
    }

    private fun credentialsToWireJson(creds: ProviderCredentials): JSONObject = when (creds) {
        is ProviderCredentials.Microsoft -> JSONObject().apply {
            put("provider", "microsoft")
            put("apiKey", creds.apiKey)
            creds.region?.let { put("region", it) }
        }
        is ProviderCredentials.Zpk -> JSONObject().apply {
            put("provider", "zpk")
            put("applicationId", creds.applicationId)
            put("apiKey", creds.apiKey)
        }
        is ProviderCredentials.Lara -> JSONObject().apply {
            put("provider", "lara")
            put("accessKeyId", creds.accessKeyId)
            put("accessKeySecret", creds.accessKeySecret)
        }
        is ProviderCredentials.Traduck -> JSONObject().apply {
            put("provider", "traduck")
            put("apiKey", creds.apiKey)
        }
        is ProviderCredentials.DeepL -> JSONObject().apply {
            put("provider", "deepl")
            put("apiKey", creds.apiKey)
        }
    }

    private fun extractWireCredentials(provider: CloudProvider, cfg: JSONObject): Pair<String, String?>? = when (provider) {
        CloudProvider.MICROSOFT -> {
            val key = cfg.optString("apiKey").ifEmpty { return null }
            val region = if (cfg.has("region") && !cfg.isNull("region")) cfg.optString("region").ifEmpty { null } else null
            Pair(key, region)
        }
        CloudProvider.ZPK -> {
            val appId = cfg.optString("applicationId").ifEmpty { return null }
            val key = cfg.optString("apiKey").ifEmpty { return null }
            Pair(appId, key)
        }
        CloudProvider.LARA -> {
            val id = cfg.optString("accessKeyId").ifEmpty { return null }
            val secret = cfg.optString("accessKeySecret").ifEmpty { return null }
            Pair(id, secret)
        }
        CloudProvider.TRADUCK, CloudProvider.DEEPL -> {
            val key = cfg.optString("apiKey").ifEmpty { return null }
            Pair(key, null)
        }
    }

    private fun manage(
        call: PluginCall,
        invalidate: Boolean = true,
        block: () -> TranslationProvidersSnapshot,
    ) {
        main.post {
            if (destroyed) return@post
            if (invalidate) {
                cancelActive()
                completed = null
            }
            scope.launch {
                val response = runOperation(CloudFailureCode.STORAGE) { Result(block().toJson()) }
                main.post { if (!destroyed) deliver(call, response) }
            }
        }
    }

    private fun start(
        call: PluginCall,
        sessionId: String?,
        requestId: String?,
        block: suspend (Request) -> Result,
    ) {
        main.post {
            if (!resumed || destroyed || (sessionId != null && !sessionIsActive(sessionId))) {
                cloudError(call, CloudFailureCode.CANCELLED)
                return@post
            }
            cancelActive()
            completed = null
            val request = Request(call, sessionId, requestId)
            active = request
            request.job = scope.launch {
                val response = runOperation(CloudFailureCode.SERVICE_ERROR) { block(request) }
                main.post delivery@{
                    if (active !== request) return@delivery
                    active = null
                    if (!resumed || (sessionId != null && !sessionIsActive(sessionId))) {
                        cloudError(call, CloudFailureCode.CANCELLED)
                        return@delivery
                    }
                    completed = response.getOrNull()?.completed
                    deliver(call, response)
                }
            }
        }
    }

    private fun cancelActive() {
        val request = active ?: return
        active = null
        request.cancelled = true
        request.job.cancel()
        if (!destroyed) cloudError(request.call, CloudFailureCode.CANCELLED)
    }

    private fun sessionIsActive(sessionId: String): Boolean = try {
        isActiveSession(sessionId)
    } catch (_: RuntimeException) {
        false
    }

    private suspend fun runOperation(
        defaultError: CloudFailureCode,
        block: suspend () -> Result,
    ): kotlin.Result<Result> = try {
        kotlin.Result.success(block())
    } catch (_: CancellationException) {
        kotlin.Result.failure(CloudTranslationFailure(CloudFailureCode.CANCELLED))
    } catch (failure: RemoteOllamaFailure) {
        kotlin.Result.failure(failure)
    } catch (failure: CloudTranslationFailure) {
        kotlin.Result.failure(failure)
    } catch (_: Exception) {
        kotlin.Result.failure(CloudTranslationFailure(defaultError))
    }

    private fun deliver(call: PluginCall, response: kotlin.Result<Result>) {
        response.fold(
            onSuccess = { LeafBridgePlugin.resolveOk(call, it.payload) },
            onFailure = { err ->
                when (err) {
                    is RemoteOllamaFailure -> LeafBridgePlugin.resolveError(call, mapRemoteError(err.code))
                    is CloudTranslationFailure -> cloudError(call, err.code)
                    else -> cloudError(call, CloudFailureCode.SERVICE_ERROR)
                }
            },
        )
    }

    private fun mapRemoteError(code: String): SafeErrorCode = when (code) {
        "missing" -> SafeErrorCode.MODEL_MISSING
        "unloaded", "HOST_UNLOADED" -> SafeErrorCode.MODEL_UNLOADED
        "timeout" -> SafeErrorCode.MODEL_TIMEOUT
        "cancelled" -> SafeErrorCode.MODEL_CANCELLED
        "out_of_memory" -> SafeErrorCode.MODEL_OUT_OF_MEMORY
        "interrupted" -> SafeErrorCode.MODEL_INTERRUPTED
        "invalid_output" -> SafeErrorCode.MODEL_INVALID_OUTPUT
        "load_failed" -> SafeErrorCode.MODEL_LOAD_FAILED
        "unexpected_reload" -> SafeErrorCode.MODEL_UNEXPECTED_RELOAD
        "HOST_DISABLED", "unavailable" -> SafeErrorCode.SERVICE_UNAVAILABLE
        "PEER_TIMEOUT" -> SafeErrorCode.PEER_TIMEOUT
        "PEER_OFFLINE" -> SafeErrorCode.PEER_OFFLINE
        else -> SafeErrorCode.MODEL_SERVICE_ERROR
    }

    private fun peerStatusToJs(snap: org.leafreader.android.peer.AndroidPeerStatusSnapshot): JSObject = JSObject().apply {
        put("online", snap.online)
        put("pathType", snap.pathType)
        snap.serverDeviceName?.let { put("serverDeviceName", it) }
        put("librarySyncCapable", snap.librarySyncCapable)
        put("credentialSyncCapable", snap.credentialSyncCapable)
        put("remoteOllamaCapable", snap.remoteOllamaCapable)
        put("remoteAnkiCapable", snap.remoteAnkiCapable)
        snap.ollamaState?.let { put("ollamaState", it) }
        snap.ollamaReason?.let { put("ollamaReason", it) }
        snap.ollamaPinOwner?.let { put("ollamaPinOwner", it) }
        snap.ollamaExpiresAt?.let { put("ollamaExpiresAt", it) }
    }

    private fun cloudError(call: PluginCall, code: CloudFailureCode) {
        LeafBridgePlugin.resolveError(call, SafeErrorCode.valueOf("CLOUD_" + code.wireId.uppercase(Locale.ROOT)))
    }

    private fun routingAdapter(provider: CloudProvider) = object : CloudTranslationAdapter {
        override suspend fun translate(text: String, context: TranslationRequestContext) =
            normalizeAdapterFailure {
                AdapterTranslationResult(adapter(provider).translate(text, context.asProviderContext()).text)
            }

        override suspend fun checkAvailability(context: TranslationRequestContext) =
            normalizeAdapterFailure {
                val result = adapter(provider).checkAvailability(context.asProviderContext())
                ProviderAvailability(AvailabilityState.fromWireId(result.state.wireId))
            }
    }

    private fun adapter(provider: CloudProvider): CloudProviderAdapter = when (val credentials = store.credentials(provider)) {
        is ProviderCredentials.Microsoft -> MicrosoftTranslatorAdapter(credentials, transport)
        is ProviderCredentials.Zpk -> ZpkAdapter(credentials, transport)
        is ProviderCredentials.Lara -> LaraAdapter(credentials, transport)
        is ProviderCredentials.Traduck -> TraduckAdapter(credentials, transport)
        is ProviderCredentials.DeepL -> DeepLAdapter(credentials, transport)
    }

    private inline fun <T> normalizeAdapterFailure(block: () -> T): T = try {
        block()
    } catch (failure: ProviderProtocolFailure) {
        throw CloudTranslationFailure(CloudFailureCode.fromWireId(failure.code.wireId))
    }

    private fun TranslationRequestContext.asProviderContext() = object : ProviderRequestContext {
        override val isCancelled: Boolean get() = this@asProviderContext.isCancelled
        override fun isCurrent() = this@asProviderContext.isCurrent()
    }

    private fun TranslationProvidersSnapshot.toJson() = JSObject().apply {
        val remoteSelected = store.isRemoteOllamaSelected()
        put("current", if (remoteSelected) "remote_ollama" else (current?.wireId ?: JSONObject.NULL))
        put("remoteOllamaAvailable", peerClient?.hasPairedPeers() ?: false)
        put("providers", JSArray().also { array ->
            providers.forEach { view ->
                array.put(JSObject().apply {
                    put("provider", view.provider.wireId)
                    put("configured", view.configured)
                    put("availability", view.availability.wireId)
                    view.resetAt?.let { put("resetAt", it) }
                    put("credentialError", view.credentialError)
                })
            }
        })
    }
}
