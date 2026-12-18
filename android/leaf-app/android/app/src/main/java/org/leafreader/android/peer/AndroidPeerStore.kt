package org.leafreader.android.peer

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import org.leafreader.android.core.credential.CredentialBinding
import org.leafreader.android.core.credential.CredentialCipher
import org.leafreader.android.core.credential.CredentialKeyLookup
import org.leafreader.android.core.credential.CredentialProvisioningGate.Decision
import org.leafreader.android.core.credential.CredentialPurpose
import org.leafreader.android.translation.AndroidKeystoreCredentialKeyResolver

internal class PeerIdentityUnreadableException : Exception("PEER_IDENTITY_UNREADABLE")

internal data class AndroidPeerIdentity(
    val deviceId: String,
    val secretKeyBytes: ByteArray,
)

internal data class AndroidPairedPeer(
    val endpointId: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val relayUrlHint: String?,
    val pairedAtMs: Long,
    val lastSeenAtMs: Long,
    val credentialSyncEnabled: Boolean,
)

internal data class AndroidCredentialSyncMeta(
    val provider: String,
    val versionId: String,
    val updatedAtMs: Long,
    val updatedBy: String,
    val tombstone: Boolean,
)

internal data class AndroidPendingAnkiWord(
    val id: String,
    val word: String,
    val context: String?,
    val notes: String?,
    val deckId: String?,
    val createdAtMs: Long,
    val lastError: String?,
)

internal fun defaultAndroidDeviceName(): String {
    val model = Build.MODEL?.trim().orEmpty()
    return if (model.isNotEmpty()) model.take(80) else "Android Phone"
}

internal data class AndroidPeerPreferences(
    val librarySyncEnabled: Boolean = false,
    val credentialSyncEnabled: Boolean = false,
    val customRelayUrl: String? = null,
    val deviceName: String = defaultAndroidDeviceName(),
)

/**
 * Device-local peer sync and identity store kept strictly inside {@code context.noBackupFilesDir}
 * so Android backups and device transfers never clone a live Ed25519 Iroh EndpointId.
 */
internal class AndroidPeerStore(context: Context) : AutoCloseable {
    companion object {
        private const val DB_NAME = "leaf_peer_sync.db"
        private const val KEYSTORE_ALIAS = "leaf.peer.identity.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }

    private val database = lazy {
        val file = File(context.applicationContext.noBackupFilesDir, DB_NAME)
        SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS peer_identity (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    device_id TEXT NOT NULL,
                    sealed_key_envelope BLOB NOT NULL,
                    created_at_ms INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS paired_peers (
                    endpoint_id TEXT PRIMARY KEY,
                    device_id TEXT NOT NULL,
                    device_name TEXT NOT NULL,
                    platform TEXT NOT NULL,
                    relay_url_hint TEXT NULL,
                    paired_at_ms INTEGER NOT NULL,
                    last_seen_at_ms INTEGER NOT NULL DEFAULT 0,
                    credential_sync_enabled INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS credential_sync_meta (
                    provider TEXT PRIMARY KEY,
                    version_id TEXT NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    updated_by TEXT NOT NULL,
                    tombstone INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS peer_preferences (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
                """.trimIndent(),
            )
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS pending_anki_words (
                    id TEXT PRIMARY KEY,
                    word TEXT NOT NULL,
                    context TEXT NULL,
                    notes TEXT NULL,
                    deck_id TEXT NULL,
                    created_at_ms INTEGER NOT NULL,
                    last_error TEXT NULL
                )
                """.trimIndent(),
            )
        }
    }
    private val db by database

    @Synchronized
    fun hasSealedIdentity(): Boolean =
        db.rawQuery("SELECT 1 FROM peer_identity WHERE id = 1", null).use { it.moveToFirst() }

    @Synchronized
    fun getOrCreateDeviceId(): String {
        db.rawQuery("SELECT device_id FROM peer_identity WHERE id = 1", null).use {
            if (it.moveToFirst()) return it.getString(0)
        }
        val stored = readPref("device_id")
        if (stored != null) return stored
        val created = UUID.randomUUID().toString()
        writePref("device_id", created)
        return created
    }

    @Synchronized
    fun getOrCreateIdentity(): AndroidPeerIdentity {
        val existing = db.rawQuery(
            "SELECT device_id, sealed_key_envelope FROM peer_identity WHERE id = 1",
            null,
        ).use { rows ->
            if (!rows.moveToFirst()) null else Pair(rows.getString(0), rows.getBlob(1))
        }
        if (existing == null) {
            return provisionFreshIdentity(resetPeers = false)
        }
        val (deviceId, envelope) = existing
        val opened = try {
            CredentialCipher(keyResolver()).open(binding(), envelope)
        } catch (_: Exception) {
            throw PeerIdentityUnreadableException()
        }
        if (!opened.isSuccess) {
            throw PeerIdentityUnreadableException()
        }
        val keyBytes = opened.plaintext()
        val copy = keyBytes.copyOf()
        keyBytes.fill(0)
        opened.wipe()
        if (copy.size != 32) {
            copy.fill(0)
            throw PeerIdentityUnreadableException()
        }
        return AndroidPeerIdentity(deviceId = deviceId, secretKeyBytes = copy)
    }

    @Synchronized
    fun resetIdentity(): AndroidPeerIdentity = provisionFreshIdentity(resetPeers = true)

    private fun provisionFreshIdentity(resetPeers: Boolean): AndroidPeerIdentity {
        val secretKey = ByteArray(32)
        SecureRandom().nextBytes(secretKey)
        try {
            var resolver = keyResolver()
            val status = resolver.resolveExisting(binding()).status()
            if (resetPeers || status == CredentialKeyLookup.Status.INVALIDATED) {
                deleteKeystoreEntry()
                resolver = keyResolver()
            }
            val cipher = CredentialCipher(resolver)
            val sealed = cipher.sealInitialRecord(binding(), secretKey) { Decision.ALLOW_NO_PRIOR_ENVELOPES }
            if (!sealed.isSuccess) {
                throw PeerIdentityUnreadableException()
            }
            val deviceId = if (resetPeers) UUID.randomUUID().toString() else getOrCreateDeviceId()
            val nowMs = System.currentTimeMillis()
            db.beginTransaction()
            try {
                if (resetPeers) {
                    db.delete("paired_peers", null, null)
                }
                db.delete("peer_identity", "id = 1", null)
                val values = ContentValues().apply {
                    put("id", 1)
                    put("device_id", deviceId)
                    put("sealed_key_envelope", sealed.envelope())
                    put("created_at_ms", nowMs)
                }
                db.insertOrThrow("peer_identity", null, values)
                writePref("device_id", deviceId)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return AndroidPeerIdentity(deviceId = deviceId, secretKeyBytes = secretKey.copyOf())
        } finally {
            secretKey.fill(0)
        }
    }

    @Synchronized
    fun listPairedPeers(): List<AndroidPairedPeer> =
        db.rawQuery(
            "SELECT endpoint_id, device_id, device_name, platform, relay_url_hint, paired_at_ms, last_seen_at_ms, credential_sync_enabled FROM paired_peers ORDER BY paired_at_ms DESC",
            null,
        ).use { c ->
            val out = mutableListOf<AndroidPairedPeer>()
            while (c.moveToNext()) {
                out.add(readPeer(c))
            }
            out
        }

    @Synchronized
    fun getPairedPeer(endpointId: String): AndroidPairedPeer? =
        db.rawQuery(
            "SELECT endpoint_id, device_id, device_name, platform, relay_url_hint, paired_at_ms, last_seen_at_ms, credential_sync_enabled FROM paired_peers WHERE endpoint_id = ?",
            arrayOf(endpointId),
        ).use { c -> if (c.moveToFirst()) readPeer(c) else null }

    @Synchronized
    fun upsertPairedPeer(peer: AndroidPairedPeer) {
        val v = ContentValues().apply {
            put("endpoint_id", peer.endpointId)
            put("device_id", peer.deviceId)
            put("device_name", peer.deviceName)
            put("platform", peer.platform)
            if (peer.relayUrlHint == null) putNull("relay_url_hint") else put("relay_url_hint", peer.relayUrlHint)
            put("paired_at_ms", peer.pairedAtMs)
            put("last_seen_at_ms", peer.lastSeenAtMs)
            put("credential_sync_enabled", if (peer.credentialSyncEnabled) 1 else 0)
        }
        db.insertWithOnConflict("paired_peers", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun updatePeerLastSeen(endpointId: String, lastSeenAtMs: Long, relayUrlHint: String? = null) {
        val v = ContentValues().apply {
            put("last_seen_at_ms", lastSeenAtMs)
            if (relayUrlHint != null) put("relay_url_hint", relayUrlHint)
        }
        db.update("paired_peers", v, "endpoint_id = ?", arrayOf(endpointId))
    }

    @Synchronized
    fun removePairedPeer(endpointId: String): Boolean =
        db.delete("paired_peers", "endpoint_id = ?", arrayOf(endpointId)) > 0

    @Synchronized
    fun listCredentialSyncMeta(): List<AndroidCredentialSyncMeta> =
        db.rawQuery(
            "SELECT provider, version_id, updated_at_ms, updated_by, tombstone FROM credential_sync_meta ORDER BY provider ASC",
            null,
        ).use { c ->
            val out = mutableListOf<AndroidCredentialSyncMeta>()
            while (c.moveToNext()) {
                out.add(
                    AndroidCredentialSyncMeta(
                        provider = c.getString(0),
                        versionId = c.getString(1),
                        updatedAtMs = c.getLong(2),
                        updatedBy = c.getString(3),
                        tombstone = c.getInt(4) != 0,
                    ),
                )
            }
            out
        }

    @Synchronized
    fun getCredentialSyncMeta(provider: String): AndroidCredentialSyncMeta? =
        db.rawQuery(
            "SELECT provider, version_id, updated_at_ms, updated_by, tombstone FROM credential_sync_meta WHERE provider = ?",
            arrayOf(provider),
        ).use { c ->
            if (!c.moveToFirst()) null
            else AndroidCredentialSyncMeta(
                provider = c.getString(0),
                versionId = c.getString(1),
                updatedAtMs = c.getLong(2),
                updatedBy = c.getString(3),
                tombstone = c.getInt(4) != 0,
            )
        }

    @Synchronized
    fun upsertCredentialSyncMeta(meta: AndroidCredentialSyncMeta) {
        val v = ContentValues().apply {
            put("provider", meta.provider)
            put("version_id", meta.versionId)
            put("updated_at_ms", meta.updatedAtMs)
            put("updated_by", meta.updatedBy)
            put("tombstone", if (meta.tombstone) 1 else 0)
        }
        db.insertWithOnConflict("credential_sync_meta", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun getPreferences(): AndroidPeerPreferences =
        AndroidPeerPreferences(
            librarySyncEnabled = readPref("library_sync_enabled") == "1",
            credentialSyncEnabled = readPref("credential_sync_enabled") == "1",
            customRelayUrl = readPref("custom_relay_url"),
            deviceName = readPref("device_name") ?: defaultAndroidDeviceName(),
        )

    @Synchronized
    fun savePreferences(prefs: AndroidPeerPreferences) {
        writePref("library_sync_enabled", if (prefs.librarySyncEnabled) "1" else "0")
        writePref("credential_sync_enabled", if (prefs.credentialSyncEnabled) "1" else "0")
        if (prefs.customRelayUrl.isNullOrBlank()) {
            db.delete("peer_preferences", "key = ?", arrayOf("custom_relay_url"))
        } else {
            writePref("custom_relay_url", prefs.customRelayUrl.trim())
        }
        writePref("device_name", prefs.deviceName.trim().ifEmpty { defaultAndroidDeviceName() }.take(80))
    }

    @Synchronized
    fun enqueuePendingAnkiWord(item: AndroidPendingAnkiWord) {
        val v = ContentValues().apply {
            put("id", item.id)
            put("word", item.word)
            if (item.context != null) put("context", item.context) else putNull("context")
            if (item.notes != null) put("notes", item.notes) else putNull("notes")
            if (item.deckId != null) put("deck_id", item.deckId) else putNull("deck_id")
            put("created_at_ms", item.createdAtMs)
            if (item.lastError != null) put("last_error", item.lastError) else putNull("last_error")
        }
        db.insertWithOnConflict("pending_anki_words", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun listPendingAnkiWords(): List<AndroidPendingAnkiWord> =
        db.rawQuery(
            "SELECT id, word, context, notes, deck_id, created_at_ms, last_error FROM pending_anki_words ORDER BY created_at_ms ASC",
            null,
        ).use { c ->
            val out = mutableListOf<AndroidPendingAnkiWord>()
            while (c.moveToNext()) {
                out.add(
                    AndroidPendingAnkiWord(
                        id = c.getString(0),
                        word = c.getString(1),
                        context = if (c.isNull(2)) null else c.getString(2),
                        notes = if (c.isNull(3)) null else c.getString(3),
                        deckId = if (c.isNull(4)) null else c.getString(4),
                        createdAtMs = c.getLong(5),
                        lastError = if (c.isNull(6)) null else c.getString(6),
                    ),
                )
            }
            out
        }

    @Synchronized
    fun removePendingAnkiWord(id: String): Boolean =
        db.delete("pending_anki_words", "id = ?", arrayOf(id)) > 0

    @Synchronized
    fun updatePendingAnkiWordError(id: String, error: String?) {
        val v = ContentValues().apply {
            if (error != null) put("last_error", error.take(400)) else putNull("last_error")
        }
        db.update("pending_anki_words", v, "id = ?", arrayOf(id))
    }

    @Synchronized
    fun readCachedAnkiProfilesJson(): String? = readPref("cached_anki_profiles_json")

    @Synchronized
    fun saveCachedAnkiProfilesJson(json: String) {
        writePref("cached_anki_profiles_json", json)
    }

    private fun readPref(key: String): String? =
        db.rawQuery("SELECT value FROM peer_preferences WHERE key = ?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun writePref(key: String, value: String) {
        val v = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        db.insertWithOnConflict("peer_preferences", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun readPeer(c: android.database.Cursor): AndroidPairedPeer =
        AndroidPairedPeer(
            endpointId = c.getString(0),
            deviceId = c.getString(1),
            deviceName = c.getString(2),
            platform = c.getString(3),
            relayUrlHint = if (c.isNull(4)) null else c.getString(4),
            pairedAtMs = c.getLong(5),
            lastSeenAtMs = c.getLong(6),
            credentialSyncEnabled = c.getInt(7) != 0,
        )

    private fun binding() = CredentialBinding("iroh", "local-device", CredentialPurpose.PEER_IDENTITY)

    private fun keyResolver() = AndroidKeystoreCredentialKeyResolver(KEYSTORE_ALIAS)

    private fun deleteKeystoreEntry() {
        try {
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.deleteEntry(KEYSTORE_ALIAS)
        } catch (_: Exception) {
            // Best-effort cleanup during explicit identity reset
        }
    }

    override fun close() {
        if (database.isInitialized()) db.close()
    }
}
