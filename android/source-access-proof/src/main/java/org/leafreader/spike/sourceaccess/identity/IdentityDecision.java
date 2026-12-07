package org.leafreader.spike.sourceaccess.identity;

import java.util.List;
import java.util.Objects;

/**
 * Read-only identity decision produced by {@link IdentityEvaluator}.
 *
 * <p>This decision only classifies identity matches and raises conflicts or confirmation
 * requirements. It never mutates library state, never discards saved progress, and <strong>never
 * asserts EPUB validity, grants reader access, or authorizes replacement</strong>. Every action
 * (opening, adding, reference switching, or replacing) still requires separate real publication
 * validation, pass-bound or revalidated stream access, and explicit user confirmation where
 * flagged.
 *
 * <p>{@link #toString()} formats only {@link #kind()}, matched book count, and the saved-progress
 * flag, omitting book IDs and all source/package/content identifiers.
 */
public record IdentityDecision(
        Kind kind,
        List<String> matchedBookIds,
        boolean existingHasSavedProgress,
        String safeSummary) {

    /**
     * Content-identity classification for candidate import or pre-open revalidation.
     */
    public enum Kind {
        /** Same source reference and identical bounded SHA-256 content fingerprint. */
        IDENTICAL_SAME_SOURCE,
        /** Distinct source reference with identical bounded SHA-256 content fingerprint. */
        DUPLICATE_CONTENT_AT_DISTINCT_SOURCE,
        /** Same source reference whose bounded SHA-256 content fingerprint changed. */
        SOURCE_CONTENT_CHANGED,
        /**
         * Distinct source reference with different bytes sharing an exact non-authoritative
         * package ID hint. Never treated as a content duplicate and never auto-replaces; requires
         * explicit Replace / Add separately / Cancel approval and separate publication validation.
         */
        PACKAGE_REPLACEMENT_CANDIDATE,
        /** Distinct source reference with different bytes and no matching package ID hint. */
        DISTINCT_NEW_BOOK
    }

    public IdentityDecision {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(matchedBookIds, "matchedBookIds");
        Objects.requireNonNull(safeSummary, "safeSummary");
        matchedBookIds = List.copyOf(matchedBookIds);
        for (String bookId : matchedBookIds) {
            if (bookId.isBlank()) {
                throw new IllegalArgumentException("matchedBookIds elements must not be blank");
            }
        }
        if (safeSummary.isEmpty()) {
            throw new IllegalArgumentException("safeSummary must not be empty");
        }
        if (kind == Kind.DISTINCT_NEW_BOOK) {
            if (!matchedBookIds.isEmpty()) {
                throw new IllegalArgumentException(
                        "DISTINCT_NEW_BOOK must have no matchedBookIds");
            }
            if (existingHasSavedProgress) {
                throw new IllegalArgumentException(
                        "DISTINCT_NEW_BOOK cannot report existingHasSavedProgress");
            }
        } else if (matchedBookIds.isEmpty()) {
            throw new IllegalArgumentException(kind + " must reference at least one bookId");
        }
    }

    /**
     * True only when bounded content bytes match an existing library book.
     *
     * <p>A {@link Kind#PACKAGE_REPLACEMENT_CANDIDATE} has different bytes and is therefore
     * <strong>never</strong> a content duplicate.
     */
    public boolean isContentDuplicate() {
        return kind == Kind.IDENTICAL_SAME_SOURCE
                || kind == Kind.DUPLICATE_CONTENT_AT_DISTINCT_SOURCE;
    }

    /**
     * True when explicit user replacement approval and separate real publication validation are
     * required before replacing an existing book entry.
     */
    public boolean requiresExplicitReplacementApproval() {
        return kind == Kind.SOURCE_CONTENT_CHANGED
                || kind == Kind.PACKAGE_REPLACEMENT_CANDIDATE;
    }

    /**
     * True when identical bytes were supplied from a distinct source and the user must be asked
     * before changing the existing library reference.
     */
    public boolean requiresReferenceChangeConfirmation() {
        return kind == Kind.DUPLICATE_CONTENT_AT_DISTINCT_SOURCE;
    }

    /**
     * True when identity comparison raised a conflict or distinct-source duplicate requiring user
     * confirmation or explicit replacement approval before proceeding.
     *
     * <p>Returning {@code false} means only that no identity conflict was detected; it does
     * <strong>not</strong> assert EPUB validity, grant reader access, or authorize replacement.
     */
    public boolean hasIdentityConflict() {
        return requiresExplicitReplacementApproval() || requiresReferenceChangeConfirmation();
    }

    /**
     * True when identity rules permit offering "Add separately" (for example, Replace / Add
     * separately / Cancel on a package-ID-hint match, or a distinct new book), subject to separate
     * real publication validation.
     */
    public boolean allowsAddSeparately() {
        return kind == Kind.PACKAGE_REPLACEMENT_CANDIDATE
                || kind == Kind.DISTINCT_NEW_BOOK;
    }

    @Override
    public String toString() {
        return "IdentityDecision[kind=" + kind
                + ", matchedBookCount=" + matchedBookIds.size()
                + ", existingHasSavedProgress=" + existingHasSavedProgress + "]";
    }
}
