package org.leafreader.spike.sourceaccess.identity;

import java.util.Objects;

/**
 * Identity evidence for a single bounded stream pass of a candidate source.
 *
 * <p>{@code fingerprint} attests only to the single stream pass that produced it and must not be
 * assumed valid for an independently reopened stream. {@code packageIdHint} is an optional exact
 * non-blank string used purely as a non-authoritative identity hint; it never asserts EPUB validity
 * or authorizes replacement. {@link #toString()} omits {@code sourceReference}, digest hex, and
 * {@code packageIdHint}.
 */
public record CandidateIdentity(
        String sourceReference,
        ContentFingerprint fingerprint,
        String packageIdHint) {

    public CandidateIdentity {
        IdentityEvaluator.validateSourceReference(sourceReference);
        Objects.requireNonNull(fingerprint, "fingerprint");
        IdentityEvaluator.validateOptionalPackageIdHint(packageIdHint);
    }

    @Override
    public String toString() {
        return "CandidateIdentity[byteLength=" + fingerprint.byteLength()
                + ", hasPackageIdHint=" + (packageIdHint != null) + "]";
    }
}
