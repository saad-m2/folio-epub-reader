package org.leafreader.spike.sourceaccess.erasure;

import java.util.Objects;

/**
 * Result of an import or replacement-confirmation attempt.
 */
public record ImportOutcome(Status status, String bookId) {

    public enum Status {
        CREATED_FRESH,
        DUPLICATE_PRESERVED,
        NEEDS_REPLACEMENT_CONFIRMATION,
        REPLACED_FRESH,
        CONFIRMATION_REQUIRED,
        CONFIRMATION_TARGET_MISSING,
        CONFIRMATION_FINGERPRINT_MISMATCH
    }

    public ImportOutcome {
        Objects.requireNonNull(status, "status");
        if (bookId != null && bookId.isBlank()) {
            throw new IllegalArgumentException("bookId must be null or non-blank");
        }
    }

    @Override
    public String toString() {
        return "ImportOutcome[status=" + status + ", hasBookId=" + (bookId != null) + "]";
    }
}