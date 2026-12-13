package org.leafreader.android.core.credential;

/**
 * Fixed, privacy-safe failure codes for the credential cipher boundary.
 */
public enum CredentialFailureCode {
    EMPTY_PLAINTEXT("empty plaintext"),
    PLAINTEXT_TOO_LARGE("plaintext too large"),
    UNSUPPORTED_ENVELOPE_VERSION("unsupported envelope version"),
    MALFORMED_ENVELOPE("malformed envelope"),
    ENVELOPE_TOO_LARGE("envelope too large"),
    KEY_ABSENT("key absent"),
    KEY_PROVISIONING_DENIED("key provisioning denied"),
    KEY_INVALIDATED("key invalidated"),
    KEY_UNAVAILABLE("key unavailable"),
    NONCE_INVALID("nonce invalid"),
    AUTHENTICATION_FAILED("authentication failed"),
    CRYPTO_UNAVAILABLE("crypto unavailable");

    private final String safeMessage;

    CredentialFailureCode(String safeMessage) {
        this.safeMessage = safeMessage;
    }

    public String safeMessage() {
        return safeMessage;
    }
}
