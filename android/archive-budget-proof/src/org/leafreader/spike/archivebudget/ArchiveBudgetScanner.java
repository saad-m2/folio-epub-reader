package org.leafreader.spike.archivebudget;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * Narrow, host-independent, single-pass archive budget scanner built on {@link ZipInputStream}.
 *
 * <p>This is an A03 feasibility proof, not a full ZIP validator and not a production reader. It
 * wraps a non-seekable {@link InputStream} in a bounded counting layer, checks the leading ZIP
 * signature, streams entries through {@link ZipInputStream} with fixed-size buffers, and drains
 * any remaining central-directory or trailing bytes from the same bounded source before reporting
 * success.</p>
 *
 * <p>The scanner never buffers a complete archive or entry, never seeks, never extracts to disk,
 * and never trusts platform size metadata. Declared entry sizes are checked early as a fast-reject
 * hint, while actual expanded bytes are always counted and capped as data is read. The supplied
 * stream is always closed before {@link #scan} returns; a failing {@code close()} prevents a
 * success result.</p>
 *
 * <p>See the module {@code README.md} for explicit scope gaps (structural validation, parser
 * parity, unknown formats, and reopened-resource TOCTOU).</p>
 */
public final class ArchiveBudgetScanner {
    private static final int DRAIN_CHUNK = 4096;
    private static final int EXPAND_CHUNK = 1024;

    private static final int SIG_LOCAL = 0x04034b50;
    private static final int SIG_EOCD = 0x06054b50;

    public ArchiveScanResult scan(InputStream raw, ArchiveBudgetLimits limits) {
        return scan(raw, limits, CancellationSignal.NEVER);
    }

    public ArchiveScanResult scan(
            InputStream raw,
            ArchiveBudgetLimits limits,
            CancellationSignal cancellation) {
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(limits, "limits");
        Objects.requireNonNull(cancellation, "cancellation");

        BoundedCountingInputStream bounded =
                new BoundedCountingInputStream(raw, limits.maxArchiveBytes(), cancellation);
        List<ArchiveScanResult.EntryStat> entries = new ArrayList<>();
        int entryCount = 0;
        long totalExpandedBytes = 0;

        ZipInputStream zip = null;
        ArchiveScanResult outcome = null;

        try {
            checkCancelled(cancellation);

            PushbackInputStream headerPeek = new PushbackInputStream(bounded, 4);
            int leadingSignature = verifyLeadingSignature(headerPeek);

            zip = new ZipInputStream(headerPeek);
            byte[] expandBuffer = new byte[EXPAND_CHUNK];

            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                checkCancelled(cancellation);
                entryCount++;
                if (entryCount > limits.maxEntries()) {
                    throw new ScanAbortException(
                            ArchiveScanResult.Reason.ENTRY_COUNT_EXCEEDED,
                            "entry count " + entryCount + " exceeds " + limits.maxEntries());
                }

                long declaredSize = entry.getSize();
                if (declaredSize > limits.maxEntryExpandedBytes()) {
                    throw new ScanAbortException(
                            ArchiveScanResult.Reason.ENTRY_EXPANDED_BYTES_EXCEEDED,
                            "declared entry size " + declaredSize
                                    + " exceeds " + limits.maxEntryExpandedBytes());
                }
                if (declaredSize > 0
                        && declaredSize > limits.maxTotalExpandedBytes() - totalExpandedBytes) {
                    throw new ScanAbortException(
                            ArchiveScanResult.Reason.TOTAL_EXPANDED_BYTES_EXCEEDED,
                            "declared entry size " + declaredSize
                                    + " exceeds remaining total budget");
                }

                long entryExpanded = 0;
                while (true) {
                    checkCancelled(cancellation);
                    long entryRemaining = limits.maxEntryExpandedBytes() - entryExpanded;
                    long totalRemaining = limits.maxTotalExpandedBytes() - totalExpandedBytes;
                    long allowed = Math.min(entryRemaining, totalRemaining);

                    if (allowed <= 0) {
                        // Probe one byte to distinguish clean end-of-entry at the inclusive cap
                        // from a one-byte overrun.
                        int probe = zip.read(expandBuffer, 0, 1);
                        if (probe == -1) {
                            break;
                        }
                        if (probe == 0) {
                            continue;
                        }
                        entryExpanded += probe;
                        totalExpandedBytes += probe;
                        if (entryExpanded > limits.maxEntryExpandedBytes()) {
                            throw new ScanAbortException(
                                    ArchiveScanResult.Reason.ENTRY_EXPANDED_BYTES_EXCEEDED,
                                    "entry expanded bytes " + entryExpanded
                                            + " exceeds " + limits.maxEntryExpandedBytes());
                        }
                        throw new ScanAbortException(
                                ArchiveScanResult.Reason.TOTAL_EXPANDED_BYTES_EXCEEDED,
                                "total expanded bytes " + totalExpandedBytes
                                        + " exceeds " + limits.maxTotalExpandedBytes());
                    }

                    int request = (int) Math.min(expandBuffer.length, allowed);
                    int read = zip.read(expandBuffer, 0, request);
                    if (read == -1) {
                        break;
                    }
                    entryExpanded += read;
                    totalExpandedBytes += read;
                }

                zip.closeEntry();
                entries.add(new ArchiveScanResult.EntryStat(entryCount, entryExpanded));
            }

            if (leadingSignature == SIG_LOCAL && entryCount == 0) {
                throw new ScanAbortException(
                        ArchiveScanResult.Reason.TRUNCATED_ARCHIVE,
                        "truncated local file header");
            }

            // ZipInputStream stops at the central directory or EOCD; drain the rest of the raw
            // stream through the same bounded layer so central directory and trailing bytes count.
            drainSource(bounded, cancellation);
            if (leadingSignature == SIG_EOCD && bounded.bytesRead() < 22) {
                throw new ScanAbortException(
                        ArchiveScanResult.Reason.TRUNCATED_ARCHIVE,
                        "truncated end-of-central-directory record");
            }
            checkCancelled(cancellation);
        } catch (ScanAbortException abort) {
            outcome = toAbortResult(abort, entryCount, bounded.bytesRead(), totalExpandedBytes, entries);
        } catch (EOFException eof) {
            outcome = checkUnderlyingAbort(bounded, entryCount, totalExpandedBytes, entries);
            if (outcome == null) {
                outcome = ArchiveScanResult.rejected(
                        ArchiveScanResult.Reason.TRUNCATED_ARCHIVE,
                        entryCount,
                        bounded.bytesRead(),
                        totalExpandedBytes,
                        entries,
                        "unexpected end of ZIP stream");
            }
        } catch (ZipException zipError) {
            outcome = checkUnderlyingAbort(bounded, entryCount, totalExpandedBytes, entries);
            if (outcome == null) {
                ArchiveScanResult.Reason reason = isTruncatedZipMessage(zipError.getMessage())
                        ? ArchiveScanResult.Reason.TRUNCATED_ARCHIVE
                        : ArchiveScanResult.Reason.MALFORMED_ARCHIVE;
                outcome = ArchiveScanResult.rejected(
                        reason,
                        entryCount,
                        bounded.bytesRead(),
                        totalExpandedBytes,
                        entries,
                        "invalid ZIP stream");
            }
        } catch (IllegalArgumentException malformedName) {
            outcome = checkUnderlyingAbort(bounded, entryCount, totalExpandedBytes, entries);
            if (outcome == null) {
                outcome = ArchiveScanResult.rejected(
                        ArchiveScanResult.Reason.MALFORMED_ARCHIVE,
                        entryCount,
                        bounded.bytesRead(),
                        totalExpandedBytes,
                        entries,
                        "malformed ZIP metadata");
            }
        } catch (IOException ioFailure) {
            outcome = checkUnderlyingAbort(bounded, entryCount, totalExpandedBytes, entries);
            if (outcome == null) {
                outcome = ArchiveScanResult.ioError(
                        entryCount,
                        bounded.bytesRead(),
                        totalExpandedBytes,
                        entries,
                        "source read failed");
            }
        } finally {
            IOException closeFailure = closeQuietly(zip, bounded);
            if (outcome == null && closeFailure != null) {
                outcome = ArchiveScanResult.ioError(
                        entryCount,
                        bounded.bytesRead(),
                        totalExpandedBytes,
                        entries,
                        "source close failed");
            }
        }

        if (outcome != null) {
            return outcome;
        }
        if (cancellation.isCancelled()) {
            return ArchiveScanResult.cancelled(
                    entryCount, bounded.bytesRead(), totalExpandedBytes, entries);
        }
        return ArchiveScanResult.success(
                entryCount, bounded.bytesRead(), totalExpandedBytes, entries);
    }

    private static int verifyLeadingSignature(PushbackInputStream stream) throws IOException {
        byte[] header = new byte[4];
        int done = 0;
        while (done < header.length) {
            int read = stream.read(header, done, header.length - done);
            if (read == -1) {
                throw new ScanAbortException(
                        ArchiveScanResult.Reason.TRUNCATED_ARCHIVE,
                        done == 0
                                ? "empty stream has no ZIP signature"
                                : "truncated stream before ZIP signature");
            }
            done += read;
        }
        int sig = (header[0] & 0xff)
                | ((header[1] & 0xff) << 8)
                | ((header[2] & 0xff) << 16)
                | ((header[3] & 0xff) << 24);
        if (sig != SIG_LOCAL && sig != SIG_EOCD) {
            throw new ScanAbortException(
                    ArchiveScanResult.Reason.MALFORMED_ARCHIVE,
                    "unexpected leading signature");
        }
        stream.unread(header, 0, header.length);
        return sig;
    }

    private static void drainSource(
            BoundedCountingInputStream bounded,
            CancellationSignal cancellation) throws IOException {
        byte[] scratch = new byte[DRAIN_CHUNK];
        while (true) {
            checkCancelled(cancellation);
            int read = bounded.read(scratch, 0, scratch.length);
            if (read == -1) {
                return;
            }
        }
    }

    private static IOException closeQuietly(ZipInputStream zip, BoundedCountingInputStream bounded) {
        IOException failure = null;
        if (zip != null) {
            try {
                zip.close();
            } catch (IOException ex) {
                failure = ex;
            }
        }
        try {
            bounded.close();
        } catch (IOException ex) {
            if (failure == null) {
                failure = ex;
            }
        }
        return failure;
    }

    private static ArchiveScanResult checkUnderlyingAbort(
            BoundedCountingInputStream bounded,
            int entryCount,
            long totalExpandedBytes,
            List<ArchiveScanResult.EntryStat> entries) {
        ScanAbortException abort = bounded.abort();
        if (abort == null) {
            return null;
        }
        return toAbortResult(abort, entryCount, bounded.bytesRead(), totalExpandedBytes, entries);
    }

    private static ArchiveScanResult toAbortResult(
            ScanAbortException abort,
            int entryCount,
            long sourceBytesRead,
            long totalExpandedBytes,
            List<ArchiveScanResult.EntryStat> entries) {
        if (abort.reason == ArchiveScanResult.Reason.CANCELLED) {
            return ArchiveScanResult.cancelled(
                    entryCount, sourceBytesRead, totalExpandedBytes, entries);
        }
        return ArchiveScanResult.rejected(
                abort.reason,
                entryCount,
                sourceBytesRead,
                totalExpandedBytes,
                entries,
                abort.getMessage());
    }

    private static void checkCancelled(CancellationSignal cancellation) throws ScanAbortException {
        if (cancellation.isCancelled()) {
            throw new ScanAbortException(ArchiveScanResult.Reason.CANCELLED, "cancelled");
        }
    }

    private static boolean isTruncatedZipMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("unexpected end") || lower.contains("eof");
    }

    private static final class ScanAbortException extends IOException {
        private static final long serialVersionUID = 1L;
        final ArchiveScanResult.Reason reason;

        ScanAbortException(ArchiveScanResult.Reason reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    /**
     * Non-seekable raw byte counter and hard cap under {@link ZipInputStream}.
     *
     * <p>Every physical read from the underlying stream is counted, including {@code ZipInputStream}
     * read-ahead, headers, central directory, and trailing bytes. At the exact cap, a one-byte
     * probe separates clean EOF (allowed) from overrun (rejected).</p>
     */
    private static final class BoundedCountingInputStream extends InputStream {
        private final InputStream raw;
        private final long maxBytes;
        private final CancellationSignal cancellation;
        private final byte[] singleByte = new byte[1];
        private long bytesRead;
        private boolean closed;
        private ScanAbortException abort;

        BoundedCountingInputStream(
                InputStream raw,
                long maxBytes,
                CancellationSignal cancellation) {
            this.raw = raw;
            this.maxBytes = maxBytes;
            this.cancellation = cancellation;
        }

        long bytesRead() {
            return bytesRead;
        }

        ScanAbortException abort() {
            return abort;
        }

        @Override
        public int read() throws IOException {
            int n = read(singleByte, 0, 1);
            return n == -1 ? -1 : (singleByte[0] & 0xff);
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (cancellation.isCancelled()) {
                throw recordAbort(ArchiveScanResult.Reason.CANCELLED, "cancelled");
            }
            if (length == 0) {
                return 0;
            }
            long remaining = maxBytes - bytesRead;
            if (remaining <= 0) {
                int probe = raw.read(singleByte, 0, 1);
                if (probe == -1) {
                    return -1;
                }
                if (probe == 0) {
                    throw new IOException("source returned 0 bytes");
                }
                bytesRead += probe;
                throw recordAbort(
                        ArchiveScanResult.Reason.ARCHIVE_BYTES_EXCEEDED,
                        "source bytes exceed " + maxBytes);
            }
            int request = (int) Math.min(length, remaining);
            int n = raw.read(buffer, offset, request);
            if (n == 0) {
                throw new IOException("source returned 0 bytes");
            }
            if (n > 0) {
                bytesRead += n;
            }
            return n;
        }

        @Override
        public long skip(long count) throws IOException {
            if (count <= 0) {
                return 0;
            }
            byte[] scratch = new byte[(int) Math.min(count, DRAIN_CHUNK)];
            int n = read(scratch, 0, scratch.length);
            return n == -1 ? 0 : n;
        }

        @Override
        public int available() {
            return 0;
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                raw.close();
            }
        }

        private ScanAbortException recordAbort(ArchiveScanResult.Reason reason, String message) {
            if (abort == null) {
                abort = new ScanAbortException(reason, message);
            }
            return abort;
        }
    }
}
