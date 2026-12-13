package org.leafreader.android.core.credential;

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
 */
public final class CredentialCipher {
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final CredentialKeyResolver keyResolver;

    public CredentialCipher(CredentialKeyResolver keyResolver) {
        this.keyResolver = Objects.requireNonNull(keyResolver, "keyResolver");
    }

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
                | BadPaddingException | ProviderException e) {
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
                | IllegalBlockSizeException | BadPaddingException | ProviderException e) {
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
            return true;
        }
    }

    private static boolean isInitialProvisioningAuthorized(
            CredentialProvisioningGate provisioningGate) {
        try {
            return provisioningGate.checkInitialProvisioning()
                    == CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private CredentialKeyLookup lookupExisting(CredentialBinding binding) {
        try {
            CredentialKeyLookup lookup = keyResolver.resolveExisting(binding);
            return lookup == null ? CredentialKeyLookup.unavailable() : lookup;
        } catch (RuntimeException e) {
            return CredentialKeyLookup.unavailable();
        }
    }

    private CredentialKeyLookup lookupInitialProvisioning(CredentialBinding binding) {
        try {
            CredentialKeyLookup lookup = keyResolver.ensureKeyIfAbsent(binding);
            return lookup == null ? CredentialKeyLookup.unavailable() : lookup;
        } catch (RuntimeException e) {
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
            case AVAILABLE:
            default:
                return CredentialFailureCode.KEY_UNAVAILABLE;
        }
    }
}
