package org.leafreader.android.core.credential;

import java.util.Objects;

/**
 * Result of sealing a credential plaintext.
 */
public final class CredentialSealResult {
    private final byte[] envelope;
    private final CredentialFailureCode failure;

    private CredentialSealResult(byte[] envelope, CredentialFailureCode failure) {
        this.envelope = envelope;
        this.failure = failure;
    }

    static CredentialSealResult success(byte[] envelope) {
        return new CredentialSealResult(Objects.requireNonNull(envelope, "envelope").clone(), null);
    }

    static CredentialSealResult failure(CredentialFailureCode failure) {
        return new CredentialSealResult(null, Objects.requireNonNull(failure, "failure"));
    }

    public boolean isSuccess() {
        return envelope != null;
    }

    public CredentialFailureCode failure() {
        return failure;
    }

    public byte[] envelope() {
        if (envelope == null) {
            throw new IllegalStateException("seal failed");
        }
        return envelope.clone();
    }

    @Override
    public String toString() {
        return isSuccess() ? "CredentialSealResult{success}"
                : "CredentialSealResult{" + failure.name() + "}";
    }
}
