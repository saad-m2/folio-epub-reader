package org.leafreader.android.core.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable in-memory reader session handle. NEVER persisted.
 */
public final class ReaderSession {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final String sessionId;
    private final String bookId;
    private final int accessGeneration;
    private final long openedAtEpochMs;

    public ReaderSession(String sessionId, String bookId, int accessGeneration, long openedAtEpochMs) {
        this.sessionId = requireUuid(sessionId, "sessionId");
        this.bookId = requireUuid(bookId, "bookId");
        if (accessGeneration < 1) {
            throw new IllegalArgumentException("accessGeneration must be >= 1");
        }
        this.accessGeneration = accessGeneration;
        if (openedAtEpochMs < 0L) {
            throw new IllegalArgumentException("openedAtEpochMs must be >= 0");
        }
        this.openedAtEpochMs = openedAtEpochMs;
    }

    public String sessionId() {
        return sessionId;
    }

    public String bookId() {
        return bookId;
    }

    public int accessGeneration() {
        return accessGeneration;
    }

    public long openedAtEpochMs() {
        return openedAtEpochMs;
    }

    @Override
    public String toString() {
        return "ReaderSession{sessionId=" + sessionId
                + ", bookId=" + bookId
                + ", accessGeneration=" + accessGeneration
                + ", openedAtEpochMs=" + openedAtEpochMs
                + "}";
    }

    private static String requireUuid(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!UUID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must be a valid UUID");
        }
        return value;
    }
}
