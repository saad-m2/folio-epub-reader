package org.leafreader.spike.sourceaccess.erasure;

import java.util.Objects;

/**
 * Immutable library record for the A02 erasure/lifecycle proof.
 *
 * <p>Sensitive fields (document URI, saved locator, and any path-like identity) are never
 * rendered by {@link #toString()}.
 */
public record ErasureRecord(
        String bookId,
        String documentUri,
        String providerAuthority,
        String contentSha256,
        String packageIdHint,
        boolean hasCachedCover,
        String savedLocator,
        int progressPercent,
        long accessGeneration) {

    public ErasureRecord {
        bookId = requireNonBlank(bookId, "bookId");
        documentUri = requireNonBlank(documentUri, "documentUri");
        providerAuthority = requireNonBlank(providerAuthority, "providerAuthority");
        contentSha256 = requireNonBlank(contentSha256, "contentSha256");
        if (packageIdHint != null && packageIdHint.isBlank()) {
            throw new IllegalArgumentException("packageIdHint must be null or non-blank");
        }
        if (savedLocator != null && savedLocator.isBlank()) {
            throw new IllegalArgumentException("savedLocator must be null or non-blank");
        }
        if (progressPercent < 0 || progressPercent > 100) {
            throw new IllegalArgumentException("progressPercent must be between 0 and 100");
        }
        if (accessGeneration < 1L) {
            throw new IllegalArgumentException("accessGeneration must be >= 1");
        }
    }

    public ErasureRecord withProgress(String newLocator, int newProgressPercent) {
        return new ErasureRecord(bookId, documentUri, providerAuthority, contentSha256,
                packageIdHint, hasCachedCover, newLocator, newProgressPercent, accessGeneration);
    }

    public ErasureRecord withCover(boolean cover) {
        return new ErasureRecord(bookId, documentUri, providerAuthority, contentSha256,
                packageIdHint, cover, savedLocator, progressPercent, accessGeneration);
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    @Override
    public String toString() {
        return "ErasureRecord[bookIdPresent=" + !bookId.isEmpty()
                + ", providerAuthorityPresent=" + !providerAuthority.isEmpty()
                + ", contentSha256Present=" + !contentSha256.isEmpty()
                + ", hasPackageIdHint=" + (packageIdHint != null)
                + ", hasCachedCover=" + hasCachedCover
                + ", hasSavedLocator=" + (savedLocator != null)
                + ", progressPercent=" + progressPercent
                + ", accessGeneration=" + accessGeneration + "]";
    }
}