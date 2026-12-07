package org.leafreader.spike.archivebudget;

/**
 * Inclusive maximums for one bounded archive scan.
 *
 * <p>All values are toy/test limits in this feasibility proof. They are deliberately not production
 * caps; the real budget values are frozen later by {@code A03}/{@code A05}.</p>
 */
public final class ArchiveBudgetLimits {
    private final long maxArchiveBytes;
    private final int maxEntries;
    private final long maxEntryExpandedBytes;
    private final long maxTotalExpandedBytes;

    public ArchiveBudgetLimits(
            long maxArchiveBytes,
            int maxEntries,
            long maxEntryExpandedBytes,
            long maxTotalExpandedBytes) {
        if (maxArchiveBytes <= 0) {
            throw new IllegalArgumentException("maxArchiveBytes must be positive");
        }
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        if (maxEntryExpandedBytes <= 0) {
            throw new IllegalArgumentException("maxEntryExpandedBytes must be positive");
        }
        if (maxTotalExpandedBytes <= 0) {
            throw new IllegalArgumentException("maxTotalExpandedBytes must be positive");
        }
        if (maxEntryExpandedBytes > maxTotalExpandedBytes) {
            throw new IllegalArgumentException(
                    "maxEntryExpandedBytes must not exceed maxTotalExpandedBytes");
        }
        this.maxArchiveBytes = maxArchiveBytes;
        this.maxEntries = maxEntries;
        this.maxEntryExpandedBytes = maxEntryExpandedBytes;
        this.maxTotalExpandedBytes = maxTotalExpandedBytes;
    }

    /** Inclusive cap on bytes actually pulled from the source stream, including read-ahead. */
    public long maxArchiveBytes() {
        return maxArchiveBytes;
    }

    /** Inclusive cap on local file entries, including zero-length and directory entries. */
    public int maxEntries() {
        return maxEntries;
    }

    /** Inclusive cap on actual expanded bytes for a single entry. */
    public long maxEntryExpandedBytes() {
        return maxEntryExpandedBytes;
    }

    /** Inclusive cap on actual expanded bytes across all entries. */
    public long maxTotalExpandedBytes() {
        return maxTotalExpandedBytes;
    }
}
