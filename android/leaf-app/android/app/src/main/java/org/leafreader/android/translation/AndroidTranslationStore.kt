package org.leafreader.android.translation

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.KeyStore
import org.json.JSONObject
import org.leafreader.android.core.credential.CredentialBinding
import org.leafreader.android.core.credential.CredentialCipher
import org.leafreader.android.core.credential.CredentialEnvelope
import org.leafreader.android.core.credential.CredentialKeyLookup
import org.leafreader.android.core.credential.CredentialProvisioningGate.Decision
import org.leafreader.android.core.credential.CredentialPurpose
import org.leafreader.translation.adapters.ProviderCredentials
import org.leafreader.translation.adapters.ProviderProtocolFailure
import org.leafreader.translation.adapters.validateMicrosoftRegion
import org.leafreader.translation.adapters.validateSecret
import org.leafreader.translation.routing.AvailabilityState
import org.leafreader.translation.routing.CloudFailureCode
import org.leafreader.translation.routing.CloudProvider
import org.leafreader.translation.routing.CloudTranslationFailure
import org.leafreader.translation.routing.ProviderAvailability
import org.leafreader.translation.routing.ProviderStatusView
import org.leafreader.translation.routing.TranslationProvidersSnapshot
import org.leafreader.translation.routing.TranslationStateStore

/** One account per provider. Store only encrypted account payloads and routing metadata. */
internal class AndroidTranslationStore(context: Context) : TranslationStateStore, AutoCloseable {
    private val database = lazy {
        val path = File(context.noBackupFilesDir, "leaf_translation.db")
        SQLiteDatabase.openOrCreateDatabase(path, null).apply {
            execSQL("""
                CREATE TABLE IF NOT EXISTS accounts (
                    provider TEXT PRIMARY KEY,
                    envelope BLOB,
                    revision INTEGER NOT NULL DEFAULT 0,
                    availability TEXT NOT NULL DEFAULT 'unknown',
                    reset_at INTEGER,
                    is_current INTEGER NOT NULL DEFAULT 0
                )
            """.trimIndent())
            execSQL("""
                CREATE TABLE IF NOT EXISTS service_selection (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    selected_mode TEXT NOT NULL DEFAULT 'cloud'
                )
            """.trimIndent())
        }
    }
    private val db by database

    private data class Account(
        val envelope: ByteArray? = null,
        val revision: Long = 0,
        val availability: ProviderAvailability = ProviderAvailability(),
    )

    private fun account(provider: CloudProvider): Account =
        db.rawQuery(
            "SELECT envelope, revision, availability, reset_at FROM accounts WHERE provider = ?",
            arrayOf(provider.wireId),
        ).use { rows ->
            if (!rows.moveToFirst()) return Account()
            Account(
                rows.getBlob(0),
                rows.getLong(1),
                ProviderAvailability(
                    AvailabilityState.fromWireId(rows.getString(2)),
                    if (rows.isNull(3)) null else rows.getLong(3),
                ),
            )
        }

    fun isRemoteOllamaSelected(): Boolean =
        db.rawQuery("SELECT selected_mode FROM service_selection WHERE id = 1", null).use {
            it.moveToFirst() && it.getString(0) == "remote_ollama"
        }

    fun setRemoteOllamaSelected(selected: Boolean) {
        val mode = if (selected) "remote_ollama" else "cloud"
        db.execSQL(
            "INSERT INTO service_selection (id, selected_mode) VALUES (1, ?) ON CONFLICT(id) DO UPDATE SET selected_mode = excluded.selected_mode",
            arrayOf(mode),
        )
    }

    fun clearSelectedServiceToNone() {
        db.beginTransaction()
        try {
            db.execSQL("UPDATE accounts SET is_current = 0 WHERE is_current = 1")
            db.execSQL(
                "INSERT INTO service_selection (id, selected_mode) VALUES (1, 'none') ON CONFLICT(id) DO UPDATE SET selected_mode = 'none'",
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun getCurrent(): CloudProvider? =
        db.rawQuery("SELECT provider FROM accounts WHERE is_current = 1", null).use {
            if (it.moveToFirst()) CloudProvider.fromWireId(it.getString(0)) else null
        }

    override fun setCurrent(provider: CloudProvider?) {
        db.beginTransaction()
        try {
            if (provider != null && !isConfigured(provider)) {
                throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
            }
            if (provider != null && storedCredentials(provider, account(provider).envelope!!) == null) {
                throw CloudTranslationFailure(CloudFailureCode.STORAGE)
            }
            db.execSQL("UPDATE accounts SET is_current = 0 WHERE is_current = 1")
            if (provider != null) {
                db.execSQL("UPDATE accounts SET is_current = 1 WHERE provider = ?", arrayOf(provider.wireId))
                db.execSQL(
                    "INSERT INTO service_selection (id, selected_mode) VALUES (1, 'cloud') ON CONFLICT(id) DO UPDATE SET selected_mode = 'cloud'",
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun isConfigured(provider: CloudProvider): Boolean = account(provider).envelope != null

    override fun markConfigured(provider: CloudProvider) {
        throw CloudTranslationFailure(CloudFailureCode.STORAGE)
    }

    fun save(provider: CloudProvider, primary: String, secondary: String?) {
        checkedCredentials(provider, primary, secondary)
        val payload = JSONObject().put("primary", primary).put("secondary", secondary)
            .toString().toByteArray(Charsets.UTF_8)
        try {
            if (payload.size > CredentialEnvelope.MAX_PLAINTEXT_BYTES) {
                throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
            }
            val hadEnvelope = isConfigured(provider)
            var keys = keyResolver(provider)
            val binding = binding(provider)
            val keyStatus = keys.resolveExisting(binding).status()
            if (keyStatus == CredentialKeyLookup.Status.INVALIDATED) {
                deleteKey(provider)
                keys = keyResolver(provider)
            }
            val cipher = CredentialCipher(keys)
            val sealed = if (hadEnvelope && keyStatus != CredentialKeyLookup.Status.INVALIDATED) {
                cipher.seal(binding, payload)
            } else {
                cipher.sealInitialRecord(binding, payload) { Decision.ALLOW_NO_PRIOR_ENVELOPES }
            }
            if (!sealed.isSuccess) throw CloudTranslationFailure(CloudFailureCode.STORAGE)
            db.execSQL("""
                INSERT INTO accounts (provider, envelope, revision) VALUES (?, ?, 1)
                ON CONFLICT(provider) DO UPDATE SET envelope = excluded.envelope,
                    revision = revision + 1, availability = 'unknown', reset_at = NULL
            """.trimIndent(), arrayOf(provider.wireId, sealed.envelope()))
        } finally {
            payload.fill(0)
        }
    }

    override fun removeConfiguration(provider: CloudProvider) {
        db.execSQL("""
            UPDATE accounts SET envelope = NULL, revision = revision + 1,
                availability = 'unknown', reset_at = NULL, is_current = 0
            WHERE provider = ?
        """.trimIndent(), arrayOf(provider.wireId))
        // Delete the provider-specific key only after the database has removed its envelope.
        deleteKey(provider)
    }

    override fun getAvailability(provider: CloudProvider): ProviderAvailability = account(provider).availability

    override fun setAvailability(provider: CloudProvider, availability: ProviderAvailability) {
        db.update("accounts", availabilityValues(availability), "provider = ? AND envelope IS NOT NULL",
            arrayOf(provider.wireId))
    }

    override fun setAvailabilityIfRevisionMatches(
        provider: CloudProvider,
        expectedAccountRevision: Long,
        availability: ProviderAvailability,
    ): Boolean = db.update(
        "accounts", availabilityValues(availability),
        "provider = ? AND revision = ? AND envelope IS NOT NULL",
        arrayOf(provider.wireId, expectedAccountRevision.toString()),
    ) == 1

    private fun availabilityValues(availability: ProviderAvailability) = ContentValues().apply {
        put("availability", availability.state.wireId)
        put("reset_at", availability.resetAt)
    }

    override fun getAccountRevision(provider: CloudProvider): Long = account(provider).revision

    override fun getSnapshot() = TranslationProvidersSnapshot(
        getCurrent(),
        CloudProvider.FIXED_ORDER.map { provider ->
            val account = account(provider)
            ProviderStatusView(
                provider, account.envelope != null, account.availability.state, account.availability.resetAt,
                credentialError = account.envelope != null && storedCredentials(provider, account.envelope) == null,
            )
        },
    )

    fun credentials(provider: CloudProvider): ProviderCredentials {
        val envelope = account(provider).envelope ?: throw CloudTranslationFailure(CloudFailureCode.NOT_CONFIGURED)
        return storedCredentials(provider, envelope) ?: throw CloudTranslationFailure(CloudFailureCode.STORAGE)
    }

    fun tryCredentials(provider: CloudProvider): ProviderCredentials? {
        val envelope = account(provider).envelope ?: return null
        return storedCredentials(provider, envelope)
    }

    private fun storedCredentials(provider: CloudProvider, envelope: ByteArray): ProviderCredentials? {
        return try {
            val opened = CredentialCipher(keyResolver(provider)).open(binding(provider), envelope)
            if (!opened.isSuccess) return null
            val payload = opened.plaintext()
            try {
                val json = JSONObject(payload.toString(Charsets.UTF_8))
                checkedCredentials(provider, json.getString("primary"),
                    if (json.has("secondary")) json.getString("secondary") else null)
            } finally {
                payload.fill(0)
                opened.wipe()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun checkedCredentials(provider: CloudProvider, primary: String, secondary: String?): ProviderCredentials {
        try {
            validateSecret(primary)
            return when (provider) {
                CloudProvider.MICROSOFT -> {
                    validateMicrosoftRegion(secondary)
                    ProviderCredentials.Microsoft(primary, secondary)
                }
                CloudProvider.ZPK, CloudProvider.LARA -> {
                    val secret = secondary ?: throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
                    validateSecret(secret)
                    if (provider == CloudProvider.ZPK) ProviderCredentials.Zpk(primary, secret)
                    else ProviderCredentials.Lara(primary, secret)
                }
                CloudProvider.TRADUCK, CloudProvider.DEEPL -> {
                    if (secondary != null) throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
                    if (provider == CloudProvider.TRADUCK) ProviderCredentials.Traduck(primary)
                    else ProviderCredentials.DeepL(primary)
                }
            }
        } catch (_: ProviderProtocolFailure) {
            throw CloudTranslationFailure(CloudFailureCode.INVALID_REQUEST)
        }
    }

    private fun alias(provider: CloudProvider) = "leaf.translation.v1.${provider.wireId}"
    private fun binding(provider: CloudProvider) =
        CredentialBinding(provider.wireId, "default", CredentialPurpose.ACCOUNT_PAYLOAD)

    private fun keyResolver(provider: CloudProvider) = AndroidKeystoreCredentialKeyResolver(alias(provider))

    private fun deleteKey(provider: CloudProvider) {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias(provider))
    }

    override fun close() {
        if (database.isInitialized()) db.close()
    }
}
