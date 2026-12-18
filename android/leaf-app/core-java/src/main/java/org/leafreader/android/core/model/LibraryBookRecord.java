package org.leafreader.android.core.model;

import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable library book record stored in the main library store.
 *
 * <p>Redacted toString: never prints raw locator quote or URI.
 */
public final class LibraryBookRecord {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern HREF_JSON_PATTERN = Pattern.compile("\"href\"\\s*:\\s*\"([^\"]+)\"");
    private static final double MEANINGFUL_PROGRESS_DELTA = 0.001;

    private final String bookId;
    private final String title;
    private final String author;
    private final String packageIdHint;
    private final String contentSha256;
    private final long byteLength;
    private final double progress;
    private final BookAvailability availability;
    private final int accessGeneration;
    private final String locatorJson;
    private final String coverMime;
    private final String coverKey;
    private final long addedAtEpochMs;
    private final long lastOpenedAtEpochMs;
    private final long updatedAtEpochMs;
    private final long positionUpdatedAtEpochMs;
    private final String positionUpdatedBy;
    private final boolean positionSyncInitialized;

    public LibraryBookRecord(
            String bookId,
            String title,
            String author,
            String packageIdHint,
            String contentSha256,
            long byteLength,
            double progress,
            BookAvailability availability,
            int accessGeneration,
            String locatorJson,
            String coverMime,
            String coverKey,
            long addedAtEpochMs,
            long lastOpenedAtEpochMs,
            long updatedAtEpochMs) {
        this(
                bookId,
                title,
                author,
                packageIdHint,
                contentSha256,
                byteLength,
                progress,
                availability,
                accessGeneration,
                locatorJson,
                coverMime,
                coverKey,
                addedAtEpochMs,
                lastOpenedAtEpochMs,
                updatedAtEpochMs,
                0L,
                null,
                false);
    }

    public LibraryBookRecord(
            String bookId,
            String title,
            String author,
            String packageIdHint,
            String contentSha256,
            long byteLength,
            double progress,
            BookAvailability availability,
            int accessGeneration,
            String locatorJson,
            String coverMime,
            String coverKey,
            long addedAtEpochMs,
            long lastOpenedAtEpochMs,
            long updatedAtEpochMs,
            long positionUpdatedAtEpochMs,
            String positionUpdatedBy,
            boolean positionSyncInitialized) {
        this.bookId = requireUuid(bookId, "bookId");
        this.title = requireBoundedText(title, "title", 500);
        this.author = requireBoundedText(author, "author", 500);
        this.packageIdHint = normalizeNullable(packageIdHint);
        this.contentSha256 = requireSha256(contentSha256);
        if (byteLength <= 0L) {
            throw new IllegalArgumentException("byteLength must be > 0");
        }
        this.byteLength = byteLength;
        if (Double.isNaN(progress) || progress < 0.0 || progress > 1.0) {
            throw new IllegalArgumentException("progress must be between 0.0 and 1.0");
        }
        this.progress = progress;
        this.availability = Objects.requireNonNull(availability, "availability");
        if (accessGeneration < 1) {
            throw new IllegalArgumentException("accessGeneration must be >= 1");
        }
        this.accessGeneration = accessGeneration;
        this.locatorJson = normalizeNullable(locatorJson);
        this.coverMime = normalizeNullable(coverMime);
        this.coverKey = normalizeNullable(coverKey);
        if (addedAtEpochMs < 0L) {
            throw new IllegalArgumentException("addedAtEpochMs must be >= 0");
        }
        this.addedAtEpochMs = addedAtEpochMs;
        if (lastOpenedAtEpochMs < 0L) {
            throw new IllegalArgumentException("lastOpenedAtEpochMs must be >= 0");
        }
        this.lastOpenedAtEpochMs = lastOpenedAtEpochMs;
        if (updatedAtEpochMs < 0L) {
            throw new IllegalArgumentException("updatedAtEpochMs must be >= 0");
        }
        this.updatedAtEpochMs = updatedAtEpochMs;
        if (positionUpdatedAtEpochMs < 0L) {
            throw new IllegalArgumentException("positionUpdatedAtEpochMs must be >= 0");
        }
        this.positionUpdatedAtEpochMs = positionUpdatedAtEpochMs;
        String normalizedPosBy = normalizeNullable(positionUpdatedBy);
        this.positionUpdatedBy = normalizedPosBy == null ? null : requireUuid(normalizedPosBy, "positionUpdatedBy");
        this.positionSyncInitialized = positionSyncInitialized;
    }

    public String bookId() {
        return bookId;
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

    public String contentSha256() {
        return contentSha256;
    }

    public long byteLength() {
        return byteLength;
    }

    public double progress() {
        return progress;
    }

    public BookAvailability availability() {
        return availability;
    }

    public int accessGeneration() {
        return accessGeneration;
    }

    public String locatorJson() {
        return locatorJson;
    }

    public String coverMime() {
        return coverMime;
    }

    public String coverKey() {
        return coverKey;
    }

    public long addedAtEpochMs() {
        return addedAtEpochMs;
    }

    public long lastOpenedAtEpochMs() {
        return lastOpenedAtEpochMs;
    }

    public long updatedAtEpochMs() {
        return updatedAtEpochMs;
    }

    public long positionUpdatedAtEpochMs() {
        return positionUpdatedAtEpochMs;
    }

    public String positionUpdatedBy() {
        return positionUpdatedBy;
    }

    public boolean positionSyncInitialized() {
        return positionSyncInitialized;
    }

    public LibraryBookRecord withAvailability(BookAvailability newAvailability, long nowMs) {
        return new LibraryBookRecord(bookId, title, author, packageIdHint, contentSha256, byteLength,
                progress, newAvailability, accessGeneration, locatorJson, coverMime, coverKey,
                addedAtEpochMs, lastOpenedAtEpochMs, nowMs,
                positionUpdatedAtEpochMs, positionUpdatedBy, positionSyncInitialized);
    }

    public LibraryBookRecord withLocatorAndProgress(String newLocatorJson, double newProgress, long nowMs) {
        return withLocatorAndProgress(newLocatorJson, newProgress, nowMs, positionUpdatedBy);
    }

    public LibraryBookRecord withLocatorAndProgress(
            String newLocatorJson,
            double newProgress,
            long nowMs,
            String localDeviceId) {
        boolean meaningful = isMeaningfulPositionChange(this.locatorJson, this.progress, newLocatorJson, newProgress);
        long nextPosUpdatedAt = meaningful ? nowMs : this.positionUpdatedAtEpochMs;
        String nextPosUpdatedBy = meaningful ? localDeviceId : this.positionUpdatedBy;
        boolean nextSyncInit = meaningful || this.positionSyncInitialized;
        return new LibraryBookRecord(bookId, title, author, packageIdHint, contentSha256, byteLength,
                newProgress, availability, accessGeneration, newLocatorJson, coverMime, coverKey,
                addedAtEpochMs, lastOpenedAtEpochMs, nowMs,
                nextPosUpdatedAt, nextPosUpdatedBy, nextSyncInit);
    }

    public LibraryBookRecord withSyncedPosition(
            String newLocatorJson,
            double newProgress,
            long syncedPositionUpdatedAtMs,
            String syncedPositionUpdatedBy,
            long remoteLastOpenedAtMs,
            long nowMs) {
        long mergedLastOpened = Math.max(this.lastOpenedAtEpochMs, Math.max(0L, remoteLastOpenedAtMs));
        return new LibraryBookRecord(bookId, title, author, packageIdHint, contentSha256, byteLength,
                newProgress, availability, accessGeneration, newLocatorJson, coverMime, coverKey,
                addedAtEpochMs, mergedLastOpened, nowMs,
                syncedPositionUpdatedAtMs, syncedPositionUpdatedBy, true);
    }

    public LibraryBookRecord withPositionKeepFresh(String localDeviceId, long nowMs) {
        return new LibraryBookRecord(bookId, title, author, packageIdHint, contentSha256, byteLength,
                0.0, availability, accessGeneration, null, coverMime, coverKey,
                addedAtEpochMs, lastOpenedAtEpochMs, nowMs,
                nowMs, localDeviceId, true);
    }

    public LibraryBookRecord withLastOpened(long nowMs) {
        return new LibraryBookRecord(bookId, title, author, packageIdHint, contentSha256, byteLength,
                progress, availability, accessGeneration, locatorJson, coverMime, coverKey,
                addedAtEpochMs, Math.max(lastOpenedAtEpochMs, nowMs), nowMs,
                positionUpdatedAtEpochMs, positionUpdatedBy, positionSyncInitialized);
    }

    public LibraryBookRecord withRelinkedBindingPreservedProgress(int newAccessGeneration, long nowMs) {
        return new LibraryBookRecord(bookId, title, author, packageIdHint, contentSha256, byteLength,
                progress, BookAvailability.READABLE, newAccessGeneration, locatorJson, coverMime, coverKey,
                addedAtEpochMs, lastOpenedAtEpochMs, nowMs,
                positionUpdatedAtEpochMs, positionUpdatedBy, positionSyncInitialized);
    }

    public LibraryBookRecord withReplacement(
            String newTitle,
            String newAuthor,
            String newPackageIdHint,
            String newSha256,
            long newByteLength,
            String preservedLocatorJson,
            double preservedProgress,
            int newAccessGeneration,
            long nowMs) {
        boolean explicitReset = preservedLocatorJson == null;
        long nextPosUpdatedAt = explicitReset ? nowMs : positionUpdatedAtEpochMs;
        boolean nextSyncInit = explicitReset || positionSyncInitialized;
        return new LibraryBookRecord(bookId, newTitle, newAuthor, newPackageIdHint, newSha256,
                newByteLength, preservedProgress, BookAvailability.READABLE, newAccessGeneration,
                preservedLocatorJson, coverMime, coverKey, addedAtEpochMs, lastOpenedAtEpochMs, nowMs,
                nextPosUpdatedAt, positionUpdatedBy, nextSyncInit);
    }

    public static boolean isMeaningfulPositionChange(
            String oldLocatorJson,
            double oldProgress,
            String newLocatorJson,
            double newProgress) {
        if (oldLocatorJson == null && newLocatorJson == null) {
            return Math.abs(newProgress - oldProgress) > MEANINGFUL_PROGRESS_DELTA;
        }
        if (oldLocatorJson == null || newLocatorJson == null) {
            return true;
        }
        String oldHref = extractHref(oldLocatorJson);
        String newHref = extractHref(newLocatorJson);
        if (!Objects.equals(oldHref, newHref)) {
            return true;
        }
        return Math.abs(newProgress - oldProgress) > MEANINGFUL_PROGRESS_DELTA;
    }

    private static String extractHref(String locatorJson) {
        Matcher m = HREF_JSON_PATTERN.matcher(locatorJson);
        return m.find() ? m.group(1) : null;
    }

    @Override
    public String toString() {
        // Redacted: never prints raw locator quote or URI. locatorJson is omitted entirely.
        return "LibraryBookRecord{bookId=" + bookId
                + ", title=" + title
                + ", author=" + author
                + ", packageIdHint=" + (packageIdHint == null ? "null" : "<present>")
                + ", contentSha256=" + contentSha256
                + ", byteLength=" + byteLength
                + ", progress=" + progress
                + ", availability=" + availability
                + ", accessGeneration=" + accessGeneration
                + ", locatorJson=" + (locatorJson == null ? "null" : "<present>")
                + ", coverMime=" + coverMime
                + ", coverKey=" + (coverKey == null ? "null" : "<present>")
                + ", addedAtEpochMs=" + addedAtEpochMs
                + ", lastOpenedAtEpochMs=" + lastOpenedAtEpochMs
                + ", updatedAtEpochMs=" + updatedAtEpochMs
                + ", positionUpdatedAtEpochMs=" + positionUpdatedAtEpochMs
                + ", positionSyncInitialized=" + positionSyncInitialized
                + "}";
    }

    private static String requireUuid(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!UUID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException(name + " must be a valid UUID");
        }
        return value;
    }

    private static String requireSha256(String value) {
        Objects.requireNonNull(value, "contentSha256");
        if (!SHA256_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("contentSha256 must be 64 lowercase hex chars");
        }
        return value;
    }

    private static String requireBoundedText(String value, String name, int maxLen) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || value.length() > maxLen) {
            throw new IllegalArgumentException(name + " must be non-blank and <= " + maxLen + " chars");
        }
        return value;
    }

    private static String normalizeNullable(String value) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException("optional string must be null or non-blank");
        }
        return value;
    }
}
