package org.leafreader.android.translation;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.ProviderException;
import java.security.UnrecoverableKeyException;
import java.security.cert.CertificateException;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.leafreader.android.core.credential.CredentialBinding;
import org.leafreader.android.core.credential.CredentialKeyLookup;
import org.leafreader.android.core.credential.CredentialKeyResolver;
import org.leafreader.android.core.credential.SerializedAliasKeyResolver;

/**
 * Android Keystore key source for the credential cipher boundary.
 *
 * <p>Creates one AES-256-GCM key per alias under {@code AndroidKeyStore} with provider-generated
 * nonces required and no user-authentication binding. Android Keystore keys are non-exportable
 * native keys: this class never reads, copies, or serializes key bytes ({@code getEncoded()} is
 * never called), and the cipher uses the opaque {@link SecretKey} handle directly.</p>
 *
 * <p><b>No silent re-key:</b> {@link #resolveExisting} never generates a key and is used for both
 * opening envelopes and default sealing/updating. A restored or reset device that has ciphertext
 * but no Keystore key therefore reports {@link CredentialKeyLookup.Status#ABSENT}, and the caller
 * must offer an explicit reconnect/reset rather than silently re-keying the shared alias.
 * {@link #ensureKeyIfAbsent} generates a key only when the alias is absent and must only be
 * invoked through an explicit one-time provisioning flow authorized by the durable store when no
 * prior envelopes exist; if an existing entry is invalidated it is reported, not replaced. This
 * class never deletes or migrates entries.</p>
 *
 * <p><b>In-process serialization and multi-process gap:</b> lookup, initialization, and generation
 * for the same alias are serialized across all resolver instances within one process via
 * {@link SerializedAliasKeyResolver}. This prevents two concurrent first-provisioning calls in the
 * same process from overwriting a newly generated key. It does <em>not</em> coordinate across
 * separate OS processes; production integration must enforce single-process credential-store
 * ownership or cross-process durable locking.</p>
 *
 * <p>Compiling this adapter against {@code android.jar} proves API compatibility only. Device-backed
 * key generation, non-exportability at runtime, invalidation, and lock-screen/locked-keystore
 * behavior remain unrun.</p>
 */
public final class AndroidKeystoreCredentialKeyResolver implements CredentialKeyResolver {
    /** Standard Android Keystore provider name. */
    public static final String ANDROID_KEYSTORE = "AndroidKeyStore";

    /** AES key algorithm. */
    public static final String KEY_ALGORITHM = KeyProperties.KEY_ALGORITHM_AES;

    /** AES key size in bits; Android 12+ devices support 256-bit AES in the Keystore. */
    public static final int KEY_SIZE_BITS = 256;

    private final KeyStore keyStore;
    private final SerializedAliasKeyResolver coordinator;

    /**
     * Opens the Android Keystore and binds this resolver to one key alias.
     *
     * @throws KeyStoreException with a fixed message when the keystore cannot be opened; the
     *     underlying cause is intentionally not attached
     * @throws IllegalArgumentException when the alias is null or not a bounded
     *     {@code [A-Za-z0-9._-]} token
     */
    public AndroidKeystoreCredentialKeyResolver(String alias) throws KeyStoreException {
        if (alias == null || !SerializedAliasKeyResolver.ALIAS_PATTERN.matcher(alias).matches()) {
            throw new IllegalArgumentException("alias");
        }
        try {
            KeyStore store = KeyStore.getInstance(ANDROID_KEYSTORE);
            store.load(null);
            this.keyStore = store;
        } catch (KeyStoreException | IOException | NoSuchAlgorithmException
                | CertificateException | ProviderException e) {
            throw new KeyStoreException("credential key store unavailable");
        }
        this.coordinator = new SerializedAliasKeyResolver(alias, new AndroidKeystoreOperations());
    }

    @Override
    public CredentialKeyLookup resolveExisting(CredentialBinding binding) {
        return coordinator.resolveExisting(binding);
    }

    @Override
    public CredentialKeyLookup ensureKeyIfAbsent(CredentialBinding binding) {
        return coordinator.ensureKeyIfAbsent(binding);
    }

    private void generateKey(String alias) throws GeneralSecurityException {
        KeyGenerator generator = KeyGenerator.getInstance(KEY_ALGORITHM, ANDROID_KEYSTORE);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .build();
        generator.init(spec);
        generator.generateKey();
    }

    private CredentialKeyLookup existingKey(String alias) {
        try {
            Key key = keyStore.getKey(alias, null);
            if (key == null) {
                return CredentialKeyLookup.absent();
            }
            if (!(key instanceof SecretKey)) {
                return CredentialKeyLookup.unavailable();
            }
            SecretKey secretKey = (SecretKey) key;
            if (!KEY_ALGORITHM.equals(secretKey.getAlgorithm())) {
                return CredentialKeyLookup.unavailable();
            }
            return CredentialKeyLookup.available(secretKey);
        } catch (UnrecoverableKeyException e) {
            return CredentialKeyLookup.invalidated();
        } catch (KeyStoreException | NoSuchAlgorithmException | ProviderException e) {
            return CredentialKeyLookup.unavailable();
        }
    }

    private final class AndroidKeystoreOperations implements SerializedAliasKeyResolver.Operations {
        @Override
        public boolean containsAlias(String alias) throws GeneralSecurityException {
            return keyStore.containsAlias(alias);
        }

        @Override
        public void generateKey(String alias) throws GeneralSecurityException {
            AndroidKeystoreCredentialKeyResolver.this.generateKey(alias);
        }

        @Override
        public CredentialKeyLookup loadExistingKey(String alias) {
            return existingKey(alias);
        }
    }
}
