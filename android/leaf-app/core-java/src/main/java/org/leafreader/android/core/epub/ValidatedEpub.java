package org.leafreader.android.core.epub;

import java.util.Objects;

/**
 * Immutable result of a successful guarded EPUB validation.
 */
public final class ValidatedEpub {

    private final String title;
    private final String author;
    private final String packageIdHint;
    private final String sha256;
    private final long byteLength;
    private final String coverMime;
    private final byte[] coverBytes;

    public ValidatedEpub(
            String title,
            String author,
            String packageIdHint,
            String sha256,
            long byteLength,
            String coverMime,
            byte[] coverBytes) {
        this.title = requireNonBlank(title, "title");
        this.author = requireNonBlank(author, "author");
        this.packageIdHint = normalizeOptional(packageIdHint);
        this.sha256 = requireNonBlank(sha256, "sha256");
        if (byteLength <= 0L) {
            throw new IllegalArgumentException("byteLength must be > 0");
        }
        this.byteLength = byteLength;
        this.coverMime = normalizeOptional(coverMime);
        this.coverBytes = coverBytes == null ? null : coverBytes.clone();
        if ((this.coverMime == null) != (this.coverBytes == null)) {
            throw new IllegalArgumentException("coverMime and coverBytes must both be present or both be null");
        }
    }

    public String title() {
        return title;
    }

    public String author() {
        return author;
    }

    public String packageIdHint() {
        return packageIdHint;
    }

    public String sha256() {
        return sha256;
    }

    public long byteLength() {
        return byteLength;
    }

    public String coverMime() {
        return coverMime;
    }

    public byte[] coverBytes() {
        return coverBytes == null ? null : coverBytes.clone();
    }

    @Override
    public String toString() {
        return "ValidatedEpub{title=" + title
                + ", author=" + author
                + ", packageIdHint=" + (packageIdHint == null ? "null" : "<present>")
                + ", sha256=" + sha256
                + ", byteLength=" + byteLength
                + ", coverMime=" + coverMime
                + ", coverBytes=" + (coverBytes == null ? "null" : ("<" + coverBytes.length + " bytes>"))
                + "}";
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static String normalizeOptional(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }
}
