package org.leafreader.credential.crypto;

import java.util.Objects;
import javax.crypto.SecretKey;

/**
 * Outcome of asking a key source for the credential key.
 *
 * <p>Only {@link Status#AVAILABLE} carries a key. The empty statuses are distinct so a caller can
 * surface a safe reconnect/recovery state instead of silently re-keying over an existing record:
 * </p>
 *
 * <ul>
 *   <li>{@code ABSENT}: no such key exists. Neither {@code open} nor default {@code seal} creates
 *       one; only an explicit one-time provisioning flow authorized by an empty durable store may
 *       create it.</li>
 *   <li>{@code INVALIDATED}: the entry exists but the provider rejected it (for example a
 *       permanently invalidated Keystore key). Only an explicit user-driven reconnect/reset may
 *       replace it, and that is outside this proof.</li>
 *   <li>{@code UNAVAILABLE}: the keystore/provider is locked, temporarily unavailable, or threw.
 *       Retrying later is safe; replacing the record is not implied.</li>
 * </ul>
 */
public final class CredentialKeyLookup {
    /** Availability of the requested key. */
    public enum Status {
        /** A usable key was returned. */
        AVAILABLE,
        /** No key exists at the requested location. */
        ABSENT,
        /** A key exists but is invalid or permanently invalidated. */
        INVALIDATED,
        /** The key source could not answer right now. */
        UNAVAILABLE
    }

    private final Status status;
    private final SecretKey key;

    private CredentialKeyLookup(Status status, SecretKey key) {
        this.status = status;
        this.key = key;
    }

    /** Returns a lookup carrying a usable key. */
    public static CredentialKeyLookup available(SecretKey key) {
        return new CredentialKeyLookup(Status.AVAILABLE, Objects.requireNonNull(key, "key"));
    }

    /** Returns a lookup for a missing key. */
    public static CredentialKeyLookup absent() {
        return new CredentialKeyLookup(Status.ABSENT, null);
    }

    /** Returns a lookup for an invalid or permanently invalidated key. */
    public static CredentialKeyLookup invalidated() {
        return new CredentialKeyLookup(Status.INVALIDATED, null);
    }

    /** Returns a lookup for a temporarily unavailable key source. */
    public static CredentialKeyLookup unavailable() {
        return new CredentialKeyLookup(Status.UNAVAILABLE, null);
    }

    /** Returns the status; never {@code null}. */
    public Status status() {
        return status;
    }

    /**
     * Returns the key.
     *
     * @throws IllegalStateException unless {@link #status()} is {@link Status#AVAILABLE}
     */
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
