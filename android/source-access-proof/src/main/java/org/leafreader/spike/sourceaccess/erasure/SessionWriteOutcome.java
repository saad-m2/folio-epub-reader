package org.leafreader.spike.sourceaccess.erasure;

/**
 * Outcome of a session-guarded write attempt.
 */
public enum SessionWriteOutcome {
    ACCEPTED,
    REJECTED_STALE_SESSION,
    REJECTED_BOOK_MISSING,
    REJECTED_GENERATION_MISMATCH,
    REJECTED_WRONG_SESSION_KIND
}