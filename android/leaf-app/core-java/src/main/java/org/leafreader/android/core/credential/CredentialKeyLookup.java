package org.leafreader.android.core.credential;

import java.util.Objects;
import javax.crypto.SecretKey;

/**
 * Outcome of resolving a credential encryption key.
 */
public final class CredentialKeyLookup {
    public enum Status {
        AVAILABLE,
        ABSENT,
        INVALIDATED,
        UNAVAILABLE
    }

    private final Status status;
    private final SecretKey key;

    private CredentialKeyLookup(Status status, SecretKey key) {
        this.status = status;
        this.key = key;
    }

    public static CredentialKeyLookup available(SecretKey key) {
        return new CredentialKeyLookup(Status.AVAILABLE, Objects.requireNonNull(key, "key"));
    }

    public static CredentialKeyLookup absent() {
        return new CredentialKeyLookup(Status.ABSENT, null);
    }

    public static CredentialKeyLookup invalidated() {
        return new CredentialKeyLookup(Status.INVALIDATED, null);
    }

    public static CredentialKeyLookup unavailable() {
        return new CredentialKeyLookup(Status.UNAVAILABLE, null);
    }

    public Status status() {
        return status;
    }

    public SecretKey key() {
        if (status != Status.AVAILABLE) {
            throw new IllegalStateException("key unavailable");
        }
        return key;
    }

    @Override
    public String toString() {
        return "CredentialKeyLookup{" + status.name() + "}";
    }
}
