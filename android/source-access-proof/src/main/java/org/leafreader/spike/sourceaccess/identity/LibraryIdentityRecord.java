package org.leafreader.spike.sourceaccess.identity;

import java.util.Objects;

/**
 * Read-only identity snapshot of an existing library entry.
 *
 * <p>{@code sourceReference} and optional {@code packageIdHint} are compared strictly by exact
 * string equality with no trimming, case folding, or normalization. {@code packageIdHint} is purely
 * a non-authoritative identity hint. {@link #toString()} omits {@code bookId},
 * {@code sourceReference}, digest hex, and {@code packageIdHint}.
 */
public record LibraryIdentityRecord(
        String bookId,
        String sourceReference,
        ContentFingerprint fingerprint,
        String packageIdHint,
        boolean hasSavedProgress) {

    public LibraryIdentityRecord {
        Objects.requireNonNull(bookId, "bookId");
        if (bookId.isBlank()) {
            throw new IllegalArgumentException("bookId must not be blank");
        }
        IdentityEvaluator.validateSourceReference(sourceReference);
        Objects.requireNonNull(fingerprint, "fingerprint");
        IdentityEvaluator.validateOptionalPackageIdHint(packageIdHint);
    }

    @Override
    public String toString() {
        return "LibraryIdentityRecord[byteLength=" + fingerprint.byteLength()
                + ", hasPackageIdHint=" + (packageIdHint != null)
                + ", hasSavedProgress=" + hasSavedProgress + "]";
    }
}
