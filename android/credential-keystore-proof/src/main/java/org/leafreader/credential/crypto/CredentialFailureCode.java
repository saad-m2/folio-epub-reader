package org.leafreader.credential.crypto;

/**
 * Fixed, privacy-safe failure codes for the credential cipher boundary.
 *
 * <p>Every code carries one constant message. No code, message, or {@code toString()} value may
 * include plaintext, ciphertext, key material, AAD fields, provider/account identifiers, paths, or
 * an exception message/cause. {@link #AUTHENTICATION_FAILED} deliberately conflates a wrong
 * provider/account/purpose binding, a wrong key, and tampered bytes: the caller must not learn
 * which of those occurred.</p>
 */
public enum CredentialFailureCode {
    /** The plaintext to seal was empty. */
    EMPTY_PLAINTEXT("empty plaintext"),
    /** The plaintext to seal exceeded the bounded envelope capacity. */
    PLAINTEXT_TOO_LARGE("plaintext too large"),
    /** The envelope declares a format version this boundary does not implement. */
    UNSUPPORTED_ENVELOPE_VERSION("unsupported envelope version"),
    /** The envelope header, lengths, or trailing bytes are not structurally valid. */
    MALFORMED_ENVELOPE("malformed envelope"),
    /** The envelope exceeds the maximum bounded envelope size. */
    ENVELOPE_TOO_LARGE("envelope too large"),
    /** No key exists for this boundary; neither open nor default seal creates one implicitly. */
    KEY_ABSENT("key absent"),
    /** Explicit initial key provisioning was denied because no-prior-envelopes was not confirmed. */
    KEY_PROVISIONING_DENIED("key provisioning denied"),
    /** The key exists but the provider rejected it as invalid or permanently invalidated. */
    KEY_INVALIDATED("key invalidated"),
    /** The key store or provider is temporarily unavailable. */
    KEY_UNAVAILABLE("key unavailable"),
    /** The encryption provider did not supply a nonce of the required length. */
    NONCE_INVALID("nonce invalid"),
    /** Authenticated decryption failed: binding, key, or ciphertext does not verify. */
    AUTHENTICATION_FAILED("authentication failed"),
    /** A required JCA algorithm/provider operation is unavailable or failed unexpectedly. */
    CRYPTO_UNAVAILABLE("crypto unavailable");

    private final String safeMessage;

    CredentialFailureCode(String safeMessage) {
        this.safeMessage = safeMessage;
    }

    /** Returns the constant, input-independent message for this code. */
    public String safeMessage() {
        return safeMessage;
    }
}
