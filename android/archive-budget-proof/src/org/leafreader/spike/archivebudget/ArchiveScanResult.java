package org.leafreader.spike.archivebudget;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Outcome of one bounded archive scan.
 *
 * <p>A success value is produced only when the whole stream has been consumed within every limit,
 * no cancellation was observed (including before returning), and the underlying stream closed
 * cleanly. Failures and cancellations carry the counters observed up to the stop point and never
 * report {@link Status#OK}.</p>
 */
public final class ArchiveScanResult {
    public enum Status {
        OK,
        REJECTED,
        CANCELLED,
        IO_ERROR
    }

    public enum Reason {
        NONE,
        ARCHIVE_BYTES_EXCEEDED,
        ENTRY_COUNT_EXCEEDED,
        ENTRY_EXPANDED_BYTES_EXCEEDED,
        TOTAL_EXPANDED_BYTES_EXCEEDED,
        MALFORMED_ARCHIVE,
        TRUNCATED_ARCHIVE,
        CANCELLED,
        IO_ERROR
    }

    /** One entry completed during the scan. List length is bounded by {@code maxEntries}. */
    public static final class EntryStat {
        private final int index;
        private final long expandedBytes;

        EntryStat(int index, long expandedBytes) {
            this.index = index;
            this.expandedBytes = expandedBytes;
        }

        public int index() {
            return index;
        }

        public long expandedBytes() {
            return expandedBytes;
        }
    }

    private final Status status;
    private final Reason reason;
    private final int entryCount;
    private final long sourceBytesRead;
    private final long totalExpandedBytes;
    private final List<EntryStat> entries;
    private final String detail;

    private ArchiveScanResult(
            Status status,
            Reason reason,
            int entryCount,
            long sourceBytesRead,
            long totalExpandedBytes,
            List<EntryStat> entries,
            String detail) {
        this.status = status;
        this.reason = reason;
        this.entryCount = entryCount;
        this.sourceBytesRead = sourceBytesRead;
        this.totalExpandedBytes = totalExpandedBytes;
        this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        this.detail = detail;
    }

    static ArchiveScanResult success(
            int entryCount,
            long sourceBytesRead,
            long totalExpandedBytes,
            List<EntryStat> entries) {
        return new ArchiveScanResult(
                Status.OK,
                Reason.NONE,
                entryCount,
                sourceBytesRead,
                totalExpandedBytes,
                entries,
                "");
    }

    static ArchiveScanResult rejected(
            Reason reason,
            int entryCount,
            long sourceBytesRead,
            long totalExpandedBytes,
            List<EntryStat> entries,
            String detail) {
        return new ArchiveScanResult(
                Status.REJECTED,
                reason,
                entryCount,
                sourceBytesRead,
                totalExpandedBytes,
                entries,
                detail);
    }

    static ArchiveScanResult cancelled(
            int entryCount,
            long sourceBytesRead,
            long totalExpandedBytes,
            List<EntryStat> entries) {
        return new ArchiveScanResult(
                Status.CANCELLED,
                Reason.CANCELLED,
                entryCount,
                sourceBytesRead,
                totalExpandedBytes,
                entries,
                "cancelled");
    }

    static ArchiveScanResult ioError(
            int entryCount,
            long sourceBytesRead,
            long totalExpandedBytes,
            List<EntryStat> entries,
            String detail) {
        return new ArchiveScanResult(
                Status.IO_ERROR,
                Reason.IO_ERROR,
                entryCount,
                sourceBytesRead,
                totalExpandedBytes,
                entries,
                detail);
    }

    public Status status() {
        return status;
    }

    public Reason reason() {
        return reason;
    }

    public boolean isSuccess() {
        return status == Status.OK;
    }

    /** Number of entries whose headers were reached (including directories and empty entries). */
    public int entryCount() {
        return entryCount;
    }

    /** Number of entries whose data was fully read and accepted. */
    public int completedEntryCount() {
        return entries.size();
    }

    /** Every byte actually pulled from the source, including read-ahead and trailing bytes. */
    public long sourceBytesRead() {
        return sourceBytesRead;
    }

    /** Actual expanded bytes read before completion or stop point. */
    public long totalExpandedBytes() {
        return totalExpandedBytes;
    }

    public List<EntryStat> entries() {
        return entries;
    }

    public String detail() {
        return detail;
    }

    @Override
    public String toString() {
        return "ArchiveScanResult{status=" + status
                + ", reason=" + reason
                + ", entries=" + entryCount
                + ", completedEntries=" + entries.size()
                + ", sourceBytesRead=" + sourceBytesRead
                + ", totalExpandedBytes=" + totalExpandedBytes
                + ", detail='" + detail + "'}";
    }
}
