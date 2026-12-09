package org.leafreader.android.core.epub;

import java.util.Objects;

/**
 * Immutable EPUB validation/import budget limits.
 */
public final class EpubBudgetLimits {

    public static final long DEFAULT_MAX_ARCHIVE_BYTES = 64L * 1024L * 1024L;
    public static final int DEFAULT_MAX_ENTRIES = 4096;
    public static final long DEFAULT_MAX_ENTRY_EXPANDED_BYTES = 16L * 1024L * 1024L;
    public static final long DEFAULT_MAX_TOTAL_EXPANDED_BYTES = 128L * 1024L * 1024L;
    public static final long DEFAULT_MAX_XML_ENTRY_BYTES = 2L * 1024L * 1024L;
    public static final long DEFAULT_MAX_COVER_BYTES = 8L * 1024L * 1024L;
    public static final int DEFAULT_MAX_COVER_WIDTH_PX = 4096;
    public static final int DEFAULT_MAX_COVER_HEIGHT_PX = 4096;
    public static final long DEFAULT_MAX_COVER_PIXELS = 8_000_000L;

    private final long maxArchiveBytes;
    private final int maxEntries;
    private final long maxEntryExpandedBytes;
    private final long maxTotalExpandedBytes;
    private final long maxXmlEntryBytes;
    private final long maxCoverBytes;
    private final int maxCoverWidthPx;
    private final int maxCoverHeightPx;
    private final long maxCoverPixels;

    public EpubBudgetLimits(
            long maxArchiveBytes,
            int maxEntries,
            long maxEntryExpandedBytes,
            long maxTotalExpandedBytes,
            long maxXmlEntryBytes,
            long maxCoverBytes,
            int maxCoverWidthPx,
            int maxCoverHeightPx,
            long maxCoverPixels) {
        this.maxArchiveBytes = requirePositive(maxArchiveBytes, "maxArchiveBytes");
        this.maxEntries = requirePositiveInt(maxEntries, "maxEntries");
        this.maxEntryExpandedBytes = requirePositive(maxEntryExpandedBytes, "maxEntryExpandedBytes");
        this.maxTotalExpandedBytes = requirePositive(maxTotalExpandedBytes, "maxTotalExpandedBytes");
        this.maxXmlEntryBytes = requirePositive(maxXmlEntryBytes, "maxXmlEntryBytes");
        this.maxCoverBytes = requirePositive(maxCoverBytes, "maxCoverBytes");
        this.maxCoverWidthPx = requirePositiveInt(maxCoverWidthPx, "maxCoverWidthPx");
        this.maxCoverHeightPx = requirePositiveInt(maxCoverHeightPx, "maxCoverHeightPx");
        this.maxCoverPixels = requirePositive(maxCoverPixels, "maxCoverPixels");
    }

    public static EpubBudgetLimits defaults() {
        return new EpubBudgetLimits(
                DEFAULT_MAX_ARCHIVE_BYTES,
                DEFAULT_MAX_ENTRIES,
                DEFAULT_MAX_ENTRY_EXPANDED_BYTES,
                DEFAULT_MAX_TOTAL_EXPANDED_BYTES,
                DEFAULT_MAX_XML_ENTRY_BYTES,
                DEFAULT_MAX_COVER_BYTES,
                DEFAULT_MAX_COVER_WIDTH_PX,
                DEFAULT_MAX_COVER_HEIGHT_PX,
                DEFAULT_MAX_COVER_PIXELS);
    }

    public long maxArchiveBytes() {
        return maxArchiveBytes;
    }

    public int maxEntries() {
        return maxEntries;
    }

    public long maxEntryExpandedBytes() {
        return maxEntryExpandedBytes;
    }

    public long maxTotalExpandedBytes() {
        return maxTotalExpandedBytes;
    }

    public long maxXmlEntryBytes() {
        return maxXmlEntryBytes;
    }

    public long maxCoverBytes() {
        return maxCoverBytes;
    }

    public int maxCoverWidthPx() {
        return maxCoverWidthPx;
    }

    public int maxCoverHeightPx() {
        return maxCoverHeightPx;
    }

    public long maxCoverPixels() {
        return maxCoverPixels;
    }

    @Override
    public String toString() {
        return "EpubBudgetLimits{maxArchiveBytes=" + maxArchiveBytes
                + ", maxEntries=" + maxEntries
                + ", maxEntryExpandedBytes=" + maxEntryExpandedBytes
                + ", maxTotalExpandedBytes=" + maxTotalExpandedBytes
                + ", maxXmlEntryBytes=" + maxXmlEntryBytes
                + ", maxCoverBytes=" + maxCoverBytes
                + ", maxCoverWidthPx=" + maxCoverWidthPx
                + ", maxCoverHeightPx=" + maxCoverHeightPx
                + ", maxCoverPixels=" + maxCoverPixels
                + "}";
    }

    private static long requirePositive(long value, String name) {
        if (value <= 0L) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
        return value;
    }

    private static int requirePositiveInt(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
        return value;
    }
}
