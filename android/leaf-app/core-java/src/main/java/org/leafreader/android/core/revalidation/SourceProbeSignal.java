package org.leafreader.android.core.revalidation;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable probe result for a book source. Never contains URIs, document IDs, or paths.
 */
public final class SourceProbeSignal {

    public enum ProbeState {
        READABLE,
        PERMISSION_REVOKED,
        TEMPORARILY_UNAVAILABLE,
        POSITIVE_DELETION_CONFIRMED,
        MISSING_BINDING
    }

    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    private final ProbeState state;
    private final String providerAuthority;
    private final String verifiedSha256;
    private final boolean cloudNotCachedLocally;
    private final boolean grantPersisted;

    public SourceProbeSignal(
            ProbeState state,
            String providerAuthority,
            String verifiedSha256,
            boolean cloudNotCachedLocally,
            boolean grantPersisted) {
        this.state = Objects.requireNonNull(state, "state");
        this.providerAuthority = requireNonBlank(providerAuthority, "providerAuthority");
        this.verifiedSha256 = normalizeNullableSha256(verifiedSha256);
        this.cloudNotCachedLocally = cloudNotCachedLocally;
        this.grantPersisted = grantPersisted;
        if (this.verifiedSha256 != null && state != ProbeState.READABLE) {
            throw new IllegalArgumentException("verifiedSha256 is only valid for READABLE probes");
        }
    }

    public ProbeState state() {
        return state;
    }

    public String providerAuthority() {
        return providerAuthority;
    }

    public String verifiedSha256() {
        return verifiedSha256;
    }

    public boolean cloudNotCachedLocally() {
        return cloudNotCachedLocally;
    }

    public boolean grantPersisted() {
        return grantPersisted;
    }

    @Override
    public String toString() {
        // Redacted: never prints URIs, document IDs, or paths.
        return "SourceProbeSignal{state=" + state
                + ", providerAuthority=" + providerAuthority
                + ", verifiedSha256=" + (verifiedSha256 == null ? "null" : "<present>")
                + ", cloudNotCachedLocally=" + cloudNotCachedLocally
                + ", grantPersisted=" + grantPersisted
                + "}";
    }

    private static String normalizeNullableSha256(String value) {
        if (value == null) {
            return null;
        }
        if (!SHA256_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("verifiedSha256 must be 64 lowercase hex chars when present");
        }
        return value;
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}