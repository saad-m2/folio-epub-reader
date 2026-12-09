package org.leafreader.android.core.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable URI binding record stored in backup-excluded (device-local) storage.
 *
 * <p>Redacted toString: NEVER prints documentUri.
 */
public final class UriBindingRecord {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final String bookId;
    private final String documentUri;
    private final String providerAuthority;
    private final boolean grantPersisted;
    private final long boundAtEpochMs;

    public UriBindingRecord(
            String bookId,
            String documentUri,
            String providerAuthority,
            boolean grantPersisted,
            long boundAtEpochMs) {
        this.bookId = requireUuid(bookId);
        this.documentUri = requireNonBlank(documentUri, "documentUri");
        this.providerAuthority = requireNonBlank(providerAuthority, "providerAuthority");
        this.grantPersisted = grantPersisted;
        if (boundAtEpochMs < 0L) {
            throw new IllegalArgumentException("boundAtEpochMs must be >= 0");
        }
        this.boundAtEpochMs = boundAtEpochMs;
    }

    public String bookId() {
        return bookId;
    }

    public String documentUri() {
        return documentUri;
    }

    public String providerAuthority() {
        return providerAuthority;
    }

    public boolean grantPersisted() {
        return grantPersisted;
    }

    public long boundAtEpochMs() {
        return boundAtEpochMs;
    }

    @Override
    public String toString() {
        // NEVER prints documentUri.
        return "UriBindingRecord{bookId=" + bookId
                + ", documentUri=<redacted>"
                + ", providerAuthority=" + providerAuthority
                + ", grantPersisted=" + grantPersisted
                + ", boundAtEpochMs=" + boundAtEpochMs
                + "}";
    }

    private static String requireUuid(String value) {
        Objects.requireNonNull(value, "bookId");
        if (!UUID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("bookId must be a valid UUID");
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
