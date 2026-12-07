package org.leafreader.credential.crypto;

import java.util.Objects;

/** Result of sealing a credential plaintext. */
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

    /** Returns whether an envelope was produced. */
    public boolean isSuccess() {
        return envelope != null;
    }

    /** Returns the failure code, or {@code null} on success. */
    public CredentialFailureCode failure() {
        return failure;
    }

    /** Returns a defensive copy of the encoded envelope. */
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
