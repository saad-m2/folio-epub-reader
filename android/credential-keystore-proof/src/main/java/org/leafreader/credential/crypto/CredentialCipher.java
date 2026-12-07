package org.leafreader.credential.crypto;

import java.security.AlgorithmParameters;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.ProviderException;
import java.security.spec.InvalidParameterSpecException;
import java.util.Arrays;
import java.util.Objects;
import javax.crypto.AEADBadTagException;
import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Native credential cipher boundary: AES-256-GCM over a bounded, versioned envelope with
 * authenticated provider/account/purpose binding.
 *
 * <p>Guarantees enforced here:</p>
 *
 * <ul>
 *   <li><b>Fresh provider nonce:</b> sealing calls {@code Cipher.init(ENCRYPT_MODE, key)} without
 *       an IV and reads the provider-generated nonce. Callers cannot supply or reuse a nonce. A
 *       nonce that is missing or not 12 bytes fails closed.</li>
 *   <li><b>128-bit GCM tag check:</b> sealing verifies the provider's GCM tag length when exposed
 *       via {@link AlgorithmParameters} and requires exact
 *       {@code plaintext.length + AUTH_TAG_LENGTH_BYTES} ciphertext output; opening requires a
 *       128-bit {@link GCMParameterSpec}.</li>
 *   <li><b>Binding:</b> the associated data derived from provider, account, and purpose is
 *       authenticated, so an envelope cannot be moved between accounts, providers, or slots.</li>
 *   <li><b>Bounded, versioned envelope:</b> see {@link CredentialEnvelope}. Parsing happens before
 *       any key lookup.</li>
 *   <li><b>No silent re-key:</b> default {@link #seal} (for both adding records under an existing
 *       key and updating existing records) and {@link #open} use only
 *       {@link CredentialKeyResolver#resolveExisting}. One-time key creation is isolated to
 *       {@link #sealInitialRecord} and requires a fail-closed {@link CredentialProvisioningGate}
 *       confirming zero prior envelopes exist. A missing or invalidated key never silently creates
 *       or replaces a key and never falls back to plaintext.</li>
 *   <li><b>Privacy-safe failures:</b> every expected failure returns a {@link CredentialFailureCode};
 *       exception objects, messages, and causes are never propagated or logged, and the internal
 *       plaintext copy is zeroed.</li>
 * </ul>
 *
 * <p>This class performs cryptography only. It does not persist envelopes, choose aliases, wire UI,
 * manage backup exclusions, or rotate keys; those remain separate A14/A19 work.</p>
 */
public final class CredentialCipher {
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final CredentialKeyResolver keyResolver;

    /** Creates a cipher boundary over a native key source. */
    public CredentialCipher(CredentialKeyResolver keyResolver) {
        this.keyResolver = Objects.requireNonNull(keyResolver, "keyResolver");
    }

    /**
     * Seals a credential plaintext using an already-existing key only (for updates or additional
     * rows after initial provisioning).
     *
     * <p>Never creates, rotates, or replaces a key. If the key is absent, this returns
     * {@link CredentialFailureCode#KEY_ABSENT} so a restored/reset store with prior rows cannot be
     * silently re-keyed.</p>
     *
     * <p>The caller retains ownership of {@code plaintext} and should zero it after this call. This
     * method encrypts a private copy and zeroes that copy before returning.</p>
     */
    public CredentialSealResult seal(CredentialBinding binding, byte[] plaintext) {
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(plaintext, "plaintext");
        CredentialFailureCode inputError = validatePlaintextBounds(plaintext);
        if (inputError != null) {
            return CredentialSealResult.failure(inputError);
        }

        CredentialKeyLookup lookup = lookupExisting(binding);
        if (lookup.status() != CredentialKeyLookup.Status.AVAILABLE) {
            return CredentialSealResult.failure(failureFor(lookup));
        }
        return sealWithKey(binding, plaintext, lookup.key());
    }

    /**
     * Explicitly provisions the initial key if absent and seals the first credential record.
     *
     * <p>Strictly fail-closed: {@code provisioningGate} must return
     * {@link CredentialProvisioningGate.Decision#ALLOW_NO_PRIOR_ENVELOPES}. Any other decision,
     * {@code null}, or runtime exception returns
     * {@link CredentialFailureCode#KEY_PROVISIONING_DENIED} without contacting the key resolver.
     * Even when authorized, an existing invalidated key is reported as
     * {@link CredentialFailureCode#KEY_INVALIDATED} and never replaced.</p>
     *
     * <p>The caller retains ownership of {@code plaintext} and should zero it after this call. This
     * method encrypts a private copy and zeroes that copy before returning.</p>
     */
    public CredentialSealResult sealInitialRecord(
            CredentialBinding binding,
            byte[] plaintext,
            CredentialProvisioningGate provisioningGate) {
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(plaintext, "plaintext");
        Objects.requireNonNull(provisioningGate, "provisioningGate");
        CredentialFailureCode inputError = validatePlaintextBounds(plaintext);
        if (inputError != null) {
            return CredentialSealResult.failure(inputError);
        }

        if (!isInitialProvisioningAuthorized(provisioningGate)) {
            return CredentialSealResult.failure(CredentialFailureCode.KEY_PROVISIONING_DENIED);
        }

        CredentialKeyLookup lookup = lookupInitialProvisioning(binding);
        if (lookup.status() != CredentialKeyLookup.Status.AVAILABLE) {
            return CredentialSealResult.failure(failureFor(lookup));
        }
        return sealWithKey(binding, plaintext, lookup.key());
    }

    /**
     * Opens an envelope under the given binding using an already-existing key only.
     *
     * <p>Never creates or rotates a key. A missing or invalidated key yields a safe failure status
     * so the caller can offer an explicit reconnect/reset instead of overwriting old ciphertext.</p>
     */
    public CredentialOpenResult open(CredentialBinding binding, byte[] encodedEnvelope) {
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(encodedEnvelope, "encodedEnvelope");

        CredentialEnvelope.ParseResult parsed = CredentialEnvelope.parse(encodedEnvelope);
        if (!parsed.isSuccess()) {
            return CredentialOpenResult.failure(parsed.failure());
        }
        CredentialEnvelope envelope = parsed.envelope();

        CredentialKeyLookup lookup = lookupExisting(binding);
        if (lookup.status() != CredentialKeyLookup.Status.AVAILABLE) {
            return CredentialOpenResult.failure(failureFor(lookup));
        }
        SecretKey key = lookup.key();
        byte[] aad = CredentialAad.encode(binding);
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key,
                    new GCMParameterSpec(CredentialEnvelope.AUTH_TAG_LENGTH_BITS, envelope.iv()));
            cipher.updateAAD(aad);
            byte[] ciphertext = envelope.ciphertext();
            byte[] plaintext = cipher.doFinal(ciphertext);
            int expectedPlaintextLength =
                    ciphertext.length - CredentialEnvelope.AUTH_TAG_LENGTH_BYTES;
            if (plaintext.length == 0
                    || plaintext.length > CredentialEnvelope.MAX_PLAINTEXT_BYTES
                    || plaintext.length != expectedPlaintextLength) {
                Arrays.fill(plaintext, (byte) 0);
                return CredentialOpenResult.failure(CredentialFailureCode.MALFORMED_ENVELOPE);
            }
            return CredentialOpenResult.success(plaintext);
        } catch (AEADBadTagException e) {
            return CredentialOpenResult.failure(CredentialFailureCode.AUTHENTICATION_FAILED);
        } catch (InvalidKeyException e) {
            return CredentialOpenResult.failure(CredentialFailureCode.KEY_INVALIDATED);
        } catch (NoSuchAlgorithmException | NoSuchPaddingException
                | InvalidAlgorithmParameterException | IllegalBlockSizeException
                | BadPaddingException e) {
            return CredentialOpenResult.failure(CredentialFailureCode.CRYPTO_UNAVAILABLE);
        } catch (ProviderException e) {
            return CredentialOpenResult.failure(CredentialFailureCode.CRYPTO_UNAVAILABLE);
        }
    }

    private CredentialSealResult sealWithKey(
            CredentialBinding binding, byte[] plaintext, SecretKey key) {
        byte[] aad = CredentialAad.encode(binding);
        byte[] input = plaintext.clone();
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != CredentialEnvelope.IV_LENGTH_BYTES) {
                return CredentialSealResult.failure(CredentialFailureCode.NONCE_INVALID);
            }
            if (!hasExpectedTagLengthIfExposed(cipher)) {
                return CredentialSealResult.failure(CredentialFailureCode.CRYPTO_UNAVAILABLE);
            }
            cipher.updateAAD(aad);
            byte[] ciphertext = cipher.doFinal(input);
            int expectedCiphertextLength = input.length + CredentialEnvelope.AUTH_TAG_LENGTH_BYTES;
            if (ciphertext.length != expectedCiphertextLength
                    || ciphertext.length < CredentialEnvelope.AUTH_TAG_LENGTH_BYTES + 1
                    || ciphertext.length > CredentialEnvelope.MAX_CIPHERTEXT_BYTES) {
                return CredentialSealResult.failure(CredentialFailureCode.CRYPTO_UNAVAILABLE);
            }
            CredentialEnvelope envelope = new CredentialEnvelope(iv, ciphertext);
            return CredentialSealResult.success(envelope.encode());
        } catch (InvalidKeyException e) {
            return CredentialSealResult.failure(CredentialFailureCode.KEY_INVALIDATED);
        } catch (NoSuchAlgorithmException | NoSuchPaddingException
                | IllegalBlockSizeException | BadPaddingException e) {
            return CredentialSealResult.failure(CredentialFailureCode.CRYPTO_UNAVAILABLE);
        } catch (ProviderException e) {
            return CredentialSealResult.failure(CredentialFailureCode.CRYPTO_UNAVAILABLE);
        } finally {
            Arrays.fill(input, (byte) 0);
        }
    }

    private static CredentialFailureCode validatePlaintextBounds(byte[] plaintext) {
        if (plaintext.length == 0) {
            return CredentialFailureCode.EMPTY_PLAINTEXT;
        }
        if (plaintext.length > CredentialEnvelope.MAX_PLAINTEXT_BYTES) {
            return CredentialFailureCode.PLAINTEXT_TOO_LARGE;
        }
        return null;
    }

    private static boolean hasExpectedTagLengthIfExposed(Cipher cipher) {
        try {
            AlgorithmParameters params = cipher.getParameters();
            if (params == null) {
                return true;
            }
            GCMParameterSpec spec = params.getParameterSpec(GCMParameterSpec.class);
            return spec == null || spec.getTLen() == CredentialEnvelope.AUTH_TAG_LENGTH_BITS;
        } catch (InvalidParameterSpecException | RuntimeException e) {
            // Best-effort parameter check; exact ciphertext length is still strictly enforced.
            return true;
        }
    }

    private static boolean isInitialProvisioningAuthorized(
            CredentialProvisioningGate provisioningGate) {
        try {
            return provisioningGate.checkInitialProvisioning()
                    == CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES;
        } catch (RuntimeException e) {
            // Intentionally swallowed: store exception text and causes can be record- or
            // path-specific. Fail closed without touching key generation.
            return false;
        }
    }

    private CredentialKeyLookup lookupExisting(CredentialBinding binding) {
        try {
            CredentialKeyLookup lookup = keyResolver.resolveExisting(binding);
            return lookup == null ? CredentialKeyLookup.unavailable() : lookup;
        } catch (RuntimeException e) {
            // Intentionally swallowed: keystore/provider exception text and causes can be
            // device- and record-specific. Fail with a fixed status instead.
            return CredentialKeyLookup.unavailable();
        }
    }

    private CredentialKeyLookup lookupInitialProvisioning(CredentialBinding binding) {
        try {
            CredentialKeyLookup lookup = keyResolver.ensureKeyIfAbsent(binding);
            return lookup == null ? CredentialKeyLookup.unavailable() : lookup;
        } catch (RuntimeException e) {
            // Intentionally swallowed: keystore/provider exception text and causes can be
            // device- and record-specific. Fail with a fixed status instead.
            return CredentialKeyLookup.unavailable();
        }
    }

    private static CredentialFailureCode failureFor(CredentialKeyLookup lookup) {
        switch (lookup.status()) {
            case ABSENT:
                return CredentialFailureCode.KEY_ABSENT;
            case INVALIDATED:
                return CredentialFailureCode.KEY_INVALIDATED;
            case UNAVAILABLE:
                return CredentialFailureCode.KEY_UNAVAILABLE;
            case AVAILABLE:
            default:
                return CredentialFailureCode.KEY_UNAVAILABLE;
        }
    }
}
