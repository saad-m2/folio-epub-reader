package org.leafreader.credential.crypto;

import java.util.Arrays;
import java.util.Objects;

/** Result of opening a credential envelope. */
public final class CredentialOpenResult {
    private final byte[] plaintext;
    private final CredentialFailureCode failure;
    private boolean wiped;

    private CredentialOpenResult(byte[] plaintext, CredentialFailureCode failure) {
        this.plaintext = plaintext;
        this.failure = failure;
    }

    static CredentialOpenResult success(byte[] plaintext) {
        return new CredentialOpenResult(Objects.requireNonNull(plaintext, "plaintext"), null);
    }

    static CredentialOpenResult failure(CredentialFailureCode failure) {
        return new CredentialOpenResult(null, Objects.requireNonNull(failure, "failure"));
    }

    /** Returns whether plaintext was recovered. */
    public boolean isSuccess() {
        return plaintext != null;
    }

    /** Returns the failure code, or {@code null} on success. */
    public CredentialFailureCode failure() {
        return failure;
    }

    /** Returns a defensive copy of the recovered plaintext. */
    public byte[] plaintext() {
        if (plaintext == null) {
            throw new IllegalStateException("open failed");
        }
        if (wiped) {
            throw new IllegalStateException("plaintext wiped");
        }
        return plaintext.clone();
    }

    /** Zeroes the retained plaintext; later {@link #plaintext()} calls fail closed. */
    public void wipe() {
        if (plaintext != null) {
            Arrays.fill(plaintext, (byte) 0);
            wiped = true;
        }
    }

    @Override
    public String toString() {
        return isSuccess() ? "CredentialOpenResult{success}"
                : "CredentialOpenResult{" + failure.name() + "}";
    }
}
