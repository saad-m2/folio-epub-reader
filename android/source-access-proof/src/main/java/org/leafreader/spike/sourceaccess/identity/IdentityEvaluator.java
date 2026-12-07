package org.leafreader.spike.sourceaccess.identity;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Host-independent evaluator for A02/A08/A09 EPUB content-identity decisions.
 *
 * <p>This evaluator performs no disk I/O, no EPUB publication validation, no metadata extraction,
 * and no library mutations. It evaluates bounded content fingerprints alongside optional exact
 * non-authoritative package ID hints to raise conflicts and confirmation requirements while
 * leaving existing records and saved progress untouched. It never grants EPUB validity, reader
 * access, or automatic replacement.
 *
 * <p>Safe precedence for {@link #evaluateCandidate(CandidateIdentity, List)}:
 * <ol>
 *   <li>Same exact source reference with changed bytes ({@link IdentityDecision.Kind#SOURCE_CONTENT_CHANGED}).</li>
 *   <li>Same exact source reference with identical bytes ({@link IdentityDecision.Kind#IDENTICAL_SAME_SOURCE}).</li>
 *   <li>Distinct source reference with identical bytes ({@link IdentityDecision.Kind#DUPLICATE_CONTENT_AT_DISTINCT_SOURCE}).</li>
 *   <li>Distinct source reference with different bytes sharing an exact non-blank package ID hint
 *       ({@link IdentityDecision.Kind#PACKAGE_REPLACEMENT_CANDIDATE}; never a duplicate, never auto-replaces).</li>
 *   <li>Otherwise a distinct new book ({@link IdentityDecision.Kind#DISTINCT_NEW_BOOK}).</li>
 * </ol>
 */
public final class IdentityEvaluator {

    public IdentityDecision evaluateCandidate(
            CandidateIdentity candidate,
            List<LibraryIdentityRecord> existingRecords) {
        Objects.requireNonNull(candidate, "candidate");
        Objects.requireNonNull(existingRecords, "existingRecords");

        List<LibraryIdentityRecord> sameSourceChanged = new ArrayList<>();
        List<LibraryIdentityRecord> sameSourceIdentical = new ArrayList<>();
        List<LibraryIdentityRecord> distinctSourceIdentical = new ArrayList<>();
        List<LibraryIdentityRecord> packageMatches = new ArrayList<>();

        for (LibraryIdentityRecord record : existingRecords) {
            Objects.requireNonNull(record, "existingRecords element");
            boolean sameSource = candidate.sourceReference().equals(record.sourceReference());
            boolean sameContent = candidate.fingerprint().equals(record.fingerprint());

            if (sameSource) {
                if (sameContent) {
                    sameSourceIdentical.add(record);
                } else {
                    sameSourceChanged.add(record);
                }
            } else if (sameContent) {
                distinctSourceIdentical.add(record);
            } else if (candidate.packageIdHint() != null
                    && candidate.packageIdHint().equals(record.packageIdHint())) {
                packageMatches.add(record);
            }
        }

        if (!sameSourceChanged.isEmpty()) {
            return buildDecision(
                    IdentityDecision.Kind.SOURCE_CONTENT_CHANGED,
                    sameSourceChanged,
                    "Existing source bytes changed; preserve entry and progress until separate publication validation and explicit replacement approval.");
        }
        if (!sameSourceIdentical.isEmpty()) {
            return buildDecision(
                    IdentityDecision.Kind.IDENTICAL_SAME_SOURCE,
                    sameSourceIdentical,
                    "Exact same source and content fingerprint; no identity conflict, separate publication validation still required.");
        }
        if (!distinctSourceIdentical.isEmpty()) {
            return buildDecision(
                    IdentityDecision.Kind.DUPLICATE_CONTENT_AT_DISTINCT_SOURCE,
                    distinctSourceIdentical,
                    "Identical content at a distinct source; preserve progress and ask before changing reference.");
        }
        if (!packageMatches.isEmpty()) {
            return buildDecision(
                    IdentityDecision.Kind.PACKAGE_REPLACEMENT_CANDIDATE,
                    packageMatches,
                    "Different content sharing a non-authoritative package ID hint; offer Replace, Add separately, or Cancel after publication validation.");
        }
        return new IdentityDecision(
                IdentityDecision.Kind.DISTINCT_NEW_BOOK,
                List.of(),
                false,
                "Distinct new book content; no identity conflict, separate publication validation still required.");
    }

    /**
     * Evaluates a pre-open bounded fingerprint pass for one stored library record (A09).
     *
     * <p>The caller must ensure {@code observedFingerprint} was computed from the same bounded
     * stream pass bound to validation/session loading (or revalidated on reopen) rather than an
     * unrelated earlier open. A match reports no identity conflict only; it does not assert EPUB
     * validity or grant reader access on its own.
     */
    public IdentityDecision evaluatePreOpenRevalidation(
            LibraryIdentityRecord existingRecord,
            ContentFingerprint observedFingerprint) {
        Objects.requireNonNull(existingRecord, "existingRecord");
        Objects.requireNonNull(observedFingerprint, "observedFingerprint");

        if (existingRecord.fingerprint().equals(observedFingerprint)) {
            return new IdentityDecision(
                    IdentityDecision.Kind.IDENTICAL_SAME_SOURCE,
                    List.of(existingRecord.bookId()),
                    existingRecord.hasSavedProgress(),
                    "Pre-open fingerprint matches stored record; no identity conflict, separate publication validation still required.");
        }
        return new IdentityDecision(
                IdentityDecision.Kind.SOURCE_CONTENT_CHANGED,
                List.of(existingRecord.bookId()),
                existingRecord.hasSavedProgress(),
                "Source bytes changed before open; preserve entry and progress and require separate publication validation and explicit replacement approval.");
    }

    static void validateSourceReference(String sourceReference) {
        Objects.requireNonNull(sourceReference, "sourceReference");
        if (sourceReference.isEmpty() || containsWhitespace(sourceReference)) {
            throw new IllegalArgumentException(
                    "sourceReference must be non-empty and contain no whitespace");
        }
    }

    static void validateOptionalPackageIdHint(String packageIdHint) {
        if (packageIdHint != null && packageIdHint.isBlank()) {
            throw new IllegalArgumentException("packageIdHint must be null or non-blank");
        }
    }

    private static boolean containsWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static IdentityDecision buildDecision(
            IdentityDecision.Kind kind,
            List<LibraryIdentityRecord> matches,
            String safeSummary) {
        List<String> bookIds = new ArrayList<>(matches.size());
        boolean anyProgress = false;
        for (LibraryIdentityRecord match : matches) {
            bookIds.add(match.bookId());
            if (match.hasSavedProgress()) {
                anyProgress = true;
            }
        }
        return new IdentityDecision(kind, bookIds, anyProgress, safeSummary);
    }
}
