package org.leafreader.spike.sourceaccess.erasure;

import java.util.Objects;

/**
 * Handle for an active reader or translation session.
 *
 * <p>The handle binds a session to a book, the book's access generation at session open time,
 * and the observed content fingerprint. {@link #toString()} omits session, book, and content
 * identifiers.
 */
public record ActiveSessionHandle(
        String sessionId,
        String bookId,
        SessionKind kind,
        long sessionGeneration,
        String contentSha256) {

    public ActiveSessionHandle {
        Objects.requireNonNull(sessionId, "sessionId");
        if (sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        Objects.requireNonNull(bookId, "bookId");
        if (bookId.isBlank()) {
            throw new IllegalArgumentException("bookId must not be blank");
        }
        Objects.requireNonNull(kind, "kind");
        if (sessionGeneration < 1L) {
            throw new IllegalArgumentException("sessionGeneration must be >= 1");
        }
        Objects.requireNonNull(contentSha256, "contentSha256");
        if (contentSha256.isBlank()) {
            throw new IllegalArgumentException("contentSha256 must not be blank");
        }
    }

    @Override
    public String toString() {
        return "ActiveSessionHandle[kind=" + kind
                + ", sessionGeneration=" + sessionGeneration
                + ", hasSessionId=true, hasBookId=true, hasContentSha256=true]";
    }
}