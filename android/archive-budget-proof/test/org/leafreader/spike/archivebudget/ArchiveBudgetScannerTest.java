package org.leafreader.spike.archivebudget;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Plain-JVM executable test suite for {@link ArchiveBudgetScanner}.
 *
 * <p>Uses only ordinary toy fixtures (small text strings and minimal ZIP entries) with deliberately
 * small limits. No exploit payloads, no external test runner, and no Android runtime dependencies.</p>
 */
public final class ArchiveBudgetScannerTest {
    private static final String SYNTHETIC_SOURCE = "content://fixture.invalid/document/private-book.epub";
    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        ArchiveBudgetScanner scanner = new ArchiveBudgetScanner();

        run("limitsValidation", ArchiveBudgetScannerTest::testLimitsValidation);
        run("atAndOverArchiveBytesCap", () -> testAtAndOverArchiveBytesCap(scanner));
        run("trailingBytesPastReadAheadRejected", () -> testTrailingBytesPastReadAheadRejected(scanner));
        run("emptyZipAtAndOverArchiveBytesCap", () -> testEmptyZipAtAndOverArchiveBytesCap(scanner));
        run("atAndOverEntryCountCap", () -> testAtAndOverEntryCountCap(scanner));
        run("atAndOverEntryExpandedBytesCapDeflated", () -> testAtAndOverEntryExpandedBytesCapDeflated(scanner));
        run("overEntryExpandedBytesCapStoredEarlyReject", () -> testOverEntryExpandedBytesCapStoredEarlyReject(scanner));
        run("falsifiedDeclaredSizeStillCappedByActualBytes", () -> testFalsifiedDeclaredSizeStillCappedByActualBytes(scanner));
        run("atAndOverTotalExpandedBytesCap", () -> testAtAndOverTotalExpandedBytesCap(scanner));
        run("nonSeekableShortReadsUnknownLength", () -> testNonSeekableShortReadsUnknownLength(scanner));
        run("partialReadIoErrorDuringEntry", () -> testPartialReadIoErrorDuringEntry(scanner));
        run("partialReadIoErrorDuringPostScanDrain", () -> testPartialReadIoErrorDuringPostScanDrain(scanner));
        run("failingCloseNeverReturnsSuccess", () -> testFailingCloseNeverReturnsSuccess(scanner));
        run("alreadyClosedStreamReturnsIoError", () -> testAlreadyClosedStreamReturnsIoError(scanner));
        run("preCancelledReadsZeroBytesAndCloses", () -> testPreCancelledReadsZeroBytesAndCloses(scanner));
        run("midStreamCancellationStopsPromptlyAndCloses", () -> testMidStreamCancellationStopsPromptlyAndCloses(scanner));
        run("cancellationDuringPostScanDrainNeverSucceeds", () -> testCancellationDuringPostScanDrainNeverSucceeds(scanner));
        run("malformedAndTruncatedInputsRejected", () -> testMalformedAndTruncatedInputsRejected(scanner));
        run("freshInputRetryAfterEveryFailureMode", () -> testFreshInputRetryAfterEveryFailureMode(scanner));

        System.out.println("ArchiveBudgetScannerTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testLimitsValidation() {
        expectIllegalArgument(() -> new ArchiveBudgetLimits(0, 1, 1, 1));
        expectIllegalArgument(() -> new ArchiveBudgetLimits(1, 0, 1, 1));
        expectIllegalArgument(() -> new ArchiveBudgetLimits(1, 1, 0, 1));
        expectIllegalArgument(() -> new ArchiveBudgetLimits(1, 1, 1, 0));
        expectIllegalArgument(() -> new ArchiveBudgetLimits(100, 5, 200, 100));
    }

    private static void testAtAndOverArchiveBytesCap(ArchiveBudgetScanner scanner) throws IOException {
        byte[] zip = buildToyEpubLikeZip();

        TrackingStream atCapStream = new TrackingStream(zip);
        ArchiveScanResult atCap = scanner.scan(
                atCapStream,
                new ArchiveBudgetLimits(zip.length, 10, 1024, 2048));
        assertTrue(atCap.isSuccess(), "exact archive byte cap should succeed: " + atCap);
        assertEquals(ArchiveScanResult.Reason.NONE, atCap.reason(), "reason");
        assertEquals((long) zip.length, atCap.sourceBytesRead(), "sourceBytesRead at cap");
        assertEquals(3, atCap.entryCount(), "entryCount");
        assertEquals(3, atCap.completedEntryCount(), "completedEntryCount");
        assertTrue(atCapStream.closed, "stream must be closed on success");

        TrackingStream overCapStream = new TrackingStream(zip);
        ArchiveScanResult overCap = scanner.scan(
                overCapStream,
                new ArchiveBudgetLimits(zip.length - 1, 10, 1024, 2048));
        assertEquals(ArchiveScanResult.Status.REJECTED, overCap.status(), "1 byte over archive cap");
        assertEquals(ArchiveScanResult.Reason.ARCHIVE_BYTES_EXCEEDED, overCap.reason(), "reason");
        assertEquals((long) zip.length, overCap.sourceBytesRead(), "probe reads at most 1 byte over cap");
        assertTrue(overCapStream.closed, "stream must be closed on archive cap rejection");
    }

    private static void testTrailingBytesPastReadAheadRejected(ArchiveBudgetScanner scanner) throws IOException {
        byte[] baseZip = buildToyEpubLikeZip();
        byte[] trailing = new byte[1024];
        Arrays.fill(trailing, (byte) ' ');
        byte[] withTrailing = concat(baseZip, trailing);

        // Cap permits the archive itself plus part of the trailing region (>512 bytes past ZipInputStream read-ahead),
        // proving the post-scan drain catches trailing bytes beyond ZipInputStream's internal buffer.
        long cap = baseZip.length + 700L;
        TrackingStream stream = new TrackingStream(withTrailing);
        ArchiveScanResult result = scanner.scan(
                stream,
                new ArchiveBudgetLimits(cap, 10, 1024, 2048));
        assertEquals(ArchiveScanResult.Status.REJECTED, result.status(), "trailing bytes over cap");
        assertEquals(ArchiveScanResult.Reason.ARCHIVE_BYTES_EXCEEDED, result.reason(), "reason");
        assertEquals(cap + 1L, result.sourceBytesRead(), "post-scan drain stops 1 byte over cap");
        assertTrue(stream.closed, "stream must be closed");
    }

    private static void testEmptyZipAtAndOverArchiveBytesCap(ArchiveBudgetScanner scanner) throws IOException {
        byte[] emptyZip = buildEmptyZip();
        assertEquals(22, emptyZip.length, "standard empty EOCD length");

        TrackingStream atCapStream = new TrackingStream(emptyZip);
        ArchiveScanResult atCap = scanner.scan(
                atCapStream,
                new ArchiveBudgetLimits(22, 1, 16, 16));
        assertTrue(atCap.isSuccess(), "empty ZIP at exact cap should succeed: " + atCap);
        assertEquals(0, atCap.entryCount(), "entryCount");
        assertEquals(22L, atCap.sourceBytesRead(), "sourceBytesRead");
        assertTrue(atCapStream.closed, "stream closed");

        TrackingStream overCapStream = new TrackingStream(emptyZip);
        ArchiveScanResult overCap = scanner.scan(
                overCapStream,
                new ArchiveBudgetLimits(21, 1, 16, 16));
        assertEquals(ArchiveScanResult.Status.REJECTED, overCap.status(), "empty ZIP over cap");
        assertEquals(ArchiveScanResult.Reason.ARCHIVE_BYTES_EXCEEDED, overCap.reason(), "reason");
        assertTrue(overCapStream.closed, "stream closed");
    }

    private static void testAtAndOverEntryCountCap(ArchiveBudgetScanner scanner) throws IOException {
        byte[] zip = buildToyEpubLikeZip(); // 3 entries

        TrackingStream atCapStream = new TrackingStream(zip);
        ArchiveScanResult atCap = scanner.scan(
                atCapStream,
                new ArchiveBudgetLimits(zip.length, 3, 1024, 2048));
        assertTrue(atCap.isSuccess(), "exact entry cap should succeed");
        assertEquals(3, atCap.entryCount(), "entryCount");
        assertTrue(atCapStream.closed, "stream closed");

        TrackingStream overCapStream = new TrackingStream(zip);
        ArchiveScanResult overCap = scanner.scan(
                overCapStream,
                new ArchiveBudgetLimits(zip.length, 2, 1024, 2048));
        assertEquals(ArchiveScanResult.Status.REJECTED, overCap.status(), "entry count over cap");
        assertEquals(ArchiveScanResult.Reason.ENTRY_COUNT_EXCEEDED, overCap.reason(), "reason");
        assertEquals(3, overCap.entryCount(), "stopped when 3rd entry reached");
        assertEquals(2, overCap.completedEntryCount(), "only 2 entries completed");
        assertTrue(overCapStream.closed, "stream closed");
    }

    private static void testAtAndOverEntryExpandedBytesCapDeflated(ArchiveBudgetScanner scanner) throws IOException {
        String text = repeat("hello-leaf-", 12); // 132 bytes, DEFLATED with data descriptor (declared size = -1)
        byte[] zip = buildSingleDeflatedZip("chapter1.xhtml", text.getBytes(StandardCharsets.UTF_8));
        long expectedBytes = text.length();

        TrackingStream atCapStream = new TrackingStream(zip);
        ArchiveScanResult atCap = scanner.scan(
                atCapStream,
                new ArchiveBudgetLimits(zip.length, 2, expectedBytes, expectedBytes));
        assertTrue(atCap.isSuccess(), "exact per-entry cap should succeed: " + atCap);
        assertEquals(expectedBytes, atCap.totalExpandedBytes(), "expanded bytes");
        assertTrue(atCapStream.closed, "stream closed");

        TrackingStream overCapStream = new TrackingStream(zip);
        ArchiveScanResult overCap = scanner.scan(
                overCapStream,
                new ArchiveBudgetLimits(zip.length, 2, expectedBytes - 1, expectedBytes * 2));
        assertEquals(ArchiveScanResult.Status.REJECTED, overCap.status(), "1 byte over entry cap");
        assertEquals(ArchiveScanResult.Reason.ENTRY_EXPANDED_BYTES_EXCEEDED, overCap.reason(), "reason");
        assertEquals(expectedBytes, overCap.totalExpandedBytes(), "probe inflates at most 1 byte past cap");
        assertEquals(0, overCap.completedEntryCount(), "oversized entry not completed");
        assertTrue(overCapStream.closed, "stream closed");
    }

    private static void testOverEntryExpandedBytesCapStoredEarlyReject(ArchiveBudgetScanner scanner) throws IOException {
        byte[] payload = "application/epub+zip".getBytes(StandardCharsets.UTF_8); // 20 bytes STORED
        byte[] zip = buildSingleStoredZip("mimetype", payload);

        TrackingStream atCapStream = new TrackingStream(zip);
        ArchiveScanResult atCap = scanner.scan(
                atCapStream,
                new ArchiveBudgetLimits(zip.length, 2, 20, 20));
        assertTrue(atCap.isSuccess(), "stored entry at exact cap should succeed");
        assertEquals(20L, atCap.totalExpandedBytes(), "expanded bytes");
        assertTrue(atCapStream.closed, "stream closed");

        TrackingStream overCapStream = new TrackingStream(zip);
        ArchiveScanResult overCap = scanner.scan(
                overCapStream,
                new ArchiveBudgetLimits(zip.length, 2, 19, 40));
        assertEquals(ArchiveScanResult.Status.REJECTED, overCap.status(), "stored entry over declared cap");
        assertEquals(ArchiveScanResult.Reason.ENTRY_EXPANDED_BYTES_EXCEEDED, overCap.reason(), "reason");
        assertEquals(0L, overCap.totalExpandedBytes(), "early declared-size check stops before reading payload");
        assertTrue(overCapStream.closed, "stream closed");
    }

    private static void testFalsifiedDeclaredSizeStillCappedByActualBytes(ArchiveBudgetScanner scanner)
            throws IOException {
        // Ordinary 200-byte text entry with local header patched to claim uncompressed size = 10.
        byte[] payload = repeat("ordinary-text-line-\n", 10).getBytes(StandardCharsets.UTF_8); // 200 bytes
        byte[] zip = buildSingleDeflatedZipWithPatchedLocalUncompressedSize("note.txt", payload, 10);

        TrackingStream stream = new TrackingStream(zip);
        ArchiveScanResult result = scanner.scan(
                stream,
                new ArchiveBudgetLimits(zip.length + 64L, 2, 50, 100));
        assertEquals(ArchiveScanResult.Status.REJECTED, result.status(), "falsified header size must still reject");
        assertEquals(ArchiveScanResult.Reason.ENTRY_EXPANDED_BYTES_EXCEEDED, result.reason(), "reason");
        assertEquals(51L, result.totalExpandedBytes(), "stopped at 50 + 1 probe byte");
        assertTrue(stream.closed, "stream closed");
    }

    private static void testAtAndOverTotalExpandedBytesCap(ArchiveBudgetScanner scanner) throws IOException {
        byte[] partA = repeat("A", 80).getBytes(StandardCharsets.UTF_8);
        byte[] partB = repeat("B", 80).getBytes(StandardCharsets.UTF_8);
        byte[] zip = buildTwoDeflatedEntriesZip("a.txt", partA, "b.txt", partB);

        TrackingStream atCapStream = new TrackingStream(zip);
        ArchiveScanResult atCap = scanner.scan(
                atCapStream,
                new ArchiveBudgetLimits(zip.length, 5, 100, 160));
        assertTrue(atCap.isSuccess(), "exact total expanded cap should succeed");
        assertEquals(160L, atCap.totalExpandedBytes(), "totalExpandedBytes");
        assertEquals(2, atCap.completedEntryCount(), "completedEntryCount");
        assertTrue(atCapStream.closed, "stream closed");

        TrackingStream overCapStream = new TrackingStream(zip);
        ArchiveScanResult overCap = scanner.scan(
                overCapStream,
                new ArchiveBudgetLimits(zip.length, 5, 100, 159));
        assertEquals(ArchiveScanResult.Status.REJECTED, overCap.status(), "1 byte over total expanded cap");
        assertEquals(ArchiveScanResult.Reason.TOTAL_EXPANDED_BYTES_EXCEEDED, overCap.reason(), "reason");
        assertEquals(160L, overCap.totalExpandedBytes(), "probe reads at most 1 byte over total cap");
        assertEquals(1, overCap.completedEntryCount(), "first entry completed, second rejected");
        assertTrue(overCapStream.closed, "stream closed");
    }

    private static void testNonSeekableShortReadsUnknownLength(ArchiveBudgetScanner scanner) throws IOException {
        byte[] zip = buildToyEpubLikeZip();

        // Returns at most 3 bytes per read(), available() == 0, markSupported() == false.
        TrackingStream shortReadOk = new TrackingStream(zip).withMaxChunk(3);
        ArchiveScanResult ok = scanner.scan(
                shortReadOk,
                new ArchiveBudgetLimits(zip.length, 3, 256, 512));
        assertTrue(ok.isSuccess(), "short-read non-seekable stream within limits should succeed: " + ok);
        assertEquals((long) zip.length, ok.sourceBytesRead(), "all bytes accounted for");
        assertTrue(shortReadOk.readCalls > 20, "exercised many short reads");
        assertTrue(shortReadOk.closed, "stream closed");

        TrackingStream shortReadOver = new TrackingStream(zip).withMaxChunk(2);
        ArchiveScanResult over = scanner.scan(
                shortReadOver,
                new ArchiveBudgetLimits(zip.length - 1, 3, 256, 512));
        assertEquals(ArchiveScanResult.Status.REJECTED, over.status(), "short-read stream over cap");
        assertEquals(ArchiveScanResult.Reason.ARCHIVE_BYTES_EXCEEDED, over.reason(), "reason");
        assertTrue(shortReadOver.closed, "stream closed");
    }

    private static void testPartialReadIoErrorDuringEntry(ArchiveBudgetScanner scanner) throws IOException {
        byte[] zip = buildToyEpubLikeZip();
        TrackingStream failing = new TrackingStream(zip).withMaxChunk(7).failAfterBytes(40);

        ArchiveScanResult result = scanner.scan(
                failing,
                new ArchiveBudgetLimits(zip.length + 100L, 10, 1024, 2048));
        assertEquals(ArchiveScanResult.Status.IO_ERROR, result.status(), "mid-entry I/O error");
        assertEquals(ArchiveScanResult.Reason.IO_ERROR, result.reason(), "reason");
        assertTrue(!result.isSuccess(), "never returns success on partial read");
        assertTrue(failing.closed, "stream closed after I/O error");
        assertEquals("source read failed", result.detail(), "safe read failure detail");
        assertTrue(!result.toString().contains(SYNTHETIC_SOURCE), "read failure must omit the source URI");
    }

    private static void testPartialReadIoErrorDuringPostScanDrain(ArchiveBudgetScanner scanner) throws IOException {
        byte[] baseZip = buildToyEpubLikeZip();
        byte[] trailing = new byte[1024];
        byte[] withTrailing = concat(baseZip, trailing);

        // Fail deep into the trailing bytes, well after ZipInputStream finishes entries.
        int failAt = baseZip.length + 650;
        TrackingStream failingDrain = new TrackingStream(withTrailing).failAfterBytes(failAt);
        ArchiveScanResult result = scanner.scan(
                failingDrain,
                new ArchiveBudgetLimits(withTrailing.length + 100L, 10, 1024, 2048));
        assertEquals(ArchiveScanResult.Status.IO_ERROR, result.status(), "post-scan drain I/O error");
        assertEquals(ArchiveScanResult.Reason.IO_ERROR, result.reason(), "reason");
        assertTrue(!result.isSuccess(), "partial drain must not return success");
        assertTrue(failingDrain.closed, "stream closed");
    }

    private static void testFailingCloseNeverReturnsSuccess(ArchiveBudgetScanner scanner) throws IOException {
        byte[] zip = buildToyEpubLikeZip();
        TrackingStream failingClose = new TrackingStream(zip).failOnClose();

        ArchiveScanResult result = scanner.scan(
                failingClose,
                new ArchiveBudgetLimits(zip.length, 10, 1024, 2048));
        assertEquals(ArchiveScanResult.Status.IO_ERROR, result.status(), "failing close must not return OK");
        assertEquals(ArchiveScanResult.Reason.IO_ERROR, result.reason(), "reason");
        assertTrue(!result.isSuccess(), "isSuccess must be false");
        assertTrue(failingClose.closeAttempted, "close must be attempted");
        assertEquals("source close failed", result.detail(), "safe close failure detail");
        assertTrue(!result.toString().contains(SYNTHETIC_SOURCE), "close failure must omit the source URI");
    }

    private static void testAlreadyClosedStreamReturnsIoError(ArchiveBudgetScanner scanner) throws IOException {
        byte[] zip = buildToyEpubLikeZip();
        TrackingStream alreadyClosed = new TrackingStream(zip);
        alreadyClosed.close();

        ArchiveScanResult result = scanner.scan(
                alreadyClosed,
                new ArchiveBudgetLimits(zip.length, 10, 1024, 2048));
        assertEquals(ArchiveScanResult.Status.IO_ERROR, result.status(), "already closed stream");
        assertEquals(ArchiveScanResult.Reason.IO_ERROR, result.reason(), "reason");
        assertEquals(0L, result.sourceBytesRead(), "zero bytes read");
    }

    private static void testPreCancelledReadsZeroBytesAndCloses(ArchiveBudgetScanner scanner) throws IOException {
        byte[] zip = buildToyEpubLikeZip();
        TrackingStream stream = new TrackingStream(zip);

        ArchiveScanResult result = scanner.scan(
                stream,
                new ArchiveBudgetLimits(zip.length, 10, 1024, 2048),
                () -> true);
        assertEquals(ArchiveScanResult.Status.CANCELLED, result.status(), "pre-cancelled");
        assertEquals(ArchiveScanResult.Reason.CANCELLED, result.reason(), "reason");
        assertEquals(0L, result.sourceBytesRead(), "no bytes pulled when already cancelled");
        assertEquals(0, stream.readCalls, "raw read never called");
        assertTrue(stream.closed, "stream closed even when pre-cancelled");
    }

    private static void testMidStreamCancellationStopsPromptlyAndCloses(ArchiveBudgetScanner scanner)
            throws IOException {
        byte[] zip = buildToyEpubLikeZip();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        TrackingStream stream = new TrackingStream(zip)
                .withMaxChunk(8)
                .onBytesRead(bytes -> {
                    if (bytes >= 32) {
                        cancelled.set(true);
                    }
                });

        ArchiveScanResult result = scanner.scan(
                stream,
                new ArchiveBudgetLimits(zip.length, 10, 1024, 2048),
                cancelled::get);
        assertEquals(ArchiveScanResult.Status.CANCELLED, result.status(), "mid-stream cancel");
        assertEquals(ArchiveScanResult.Reason.CANCELLED, result.reason(), "reason");
        assertTrue(result.sourceBytesRead() < zip.length, "stopped before reading whole archive");
        assertTrue(stream.closed, "stream closed on cancel");
    }

    private static void testCancellationDuringPostScanDrainNeverSucceeds(ArchiveBudgetScanner scanner)
            throws IOException {
        byte[] baseZip = buildToyEpubLikeZip();
        byte[] trailing = new byte[1024];
        byte[] withTrailing = concat(baseZip, trailing);
        AtomicBoolean cancelled = new AtomicBoolean(false);

        int cancelAt = baseZip.length + 600;
        TrackingStream stream = new TrackingStream(withTrailing)
                .withMaxChunk(64)
                .onBytesRead(bytes -> {
                    if (bytes >= cancelAt) {
                        cancelled.set(true);
                    }
                });

        ArchiveScanResult result = scanner.scan(
                stream,
                new ArchiveBudgetLimits(withTrailing.length + 100L, 10, 1024, 2048),
                cancelled::get);
        assertEquals(ArchiveScanResult.Status.CANCELLED, result.status(), "cancel during drain");
        assertEquals(ArchiveScanResult.Reason.CANCELLED, result.reason(), "reason");
        assertTrue(result.sourceBytesRead() < withTrailing.length, "stopped before finishing drain");
        assertTrue(stream.closed, "stream closed");
    }

    private static void testMalformedAndTruncatedInputsRejected(ArchiveBudgetScanner scanner) throws IOException {
        ArchiveBudgetLimits generous = new ArchiveBudgetLimits(4096, 10, 1024, 2048);

        // 1. Empty 0-byte stream
        TrackingStream empty = new TrackingStream(new byte[0]);
        ArchiveScanResult emptyResult = scanner.scan(empty, generous);
        assertEquals(ArchiveScanResult.Status.REJECTED, emptyResult.status(), "empty stream");
        assertEquals(ArchiveScanResult.Reason.TRUNCATED_ARCHIVE, emptyResult.reason(), "empty reason");
        assertTrue(empty.closed, "empty stream closed");

        // 2. Non-ZIP bytes
        TrackingStream nonZip = new TrackingStream("not a zip archive".getBytes(StandardCharsets.UTF_8));
        ArchiveScanResult nonZipResult = scanner.scan(nonZip, generous);
        assertEquals(ArchiveScanResult.Status.REJECTED, nonZipResult.status(), "non-ZIP stream");
        assertEquals(ArchiveScanResult.Reason.MALFORMED_ARCHIVE, nonZipResult.reason(), "non-ZIP reason");
        assertTrue(nonZip.closed, "non-ZIP stream closed");

        // 3. Truncated local header (PK\x03\x04 + 5 bytes)
        byte[] validZip = buildSingleDeflatedZip("chapter.txt", repeat("hello world ", 20).getBytes(StandardCharsets.UTF_8));
        byte[] truncatedHeader = Arrays.copyOf(validZip, 9);
        TrackingStream truncHeaderStream = new TrackingStream(truncatedHeader);
        ArchiveScanResult truncHeaderResult = scanner.scan(truncHeaderStream, generous);
        assertEquals(ArchiveScanResult.Status.REJECTED, truncHeaderResult.status(), "truncated header");
        assertEquals(ArchiveScanResult.Reason.TRUNCATED_ARCHIVE, truncHeaderResult.reason(), "truncated header reason");
        assertTrue(truncHeaderStream.closed, "truncated header stream closed");

        // 4. Truncated mid-payload
        byte[] truncatedPayload = Arrays.copyOf(validZip, 55);
        TrackingStream truncPayloadStream = new TrackingStream(truncatedPayload);
        ArchiveScanResult truncPayloadResult = scanner.scan(truncPayloadStream, generous);
        assertEquals(ArchiveScanResult.Status.REJECTED, truncPayloadResult.status(), "truncated payload");
        assertEquals(ArchiveScanResult.Reason.TRUNCATED_ARCHIVE, truncPayloadResult.reason(), "truncated payload reason");
        assertTrue(truncPayloadStream.closed, "truncated payload stream closed");

        // 5. Corrupt DEFLATE / CRC payload
        byte[] corrupted = Arrays.copyOf(validZip, validZip.length);
        // Flip a byte inside the compressed payload (after 30-byte local header + 11-byte name "chapter.txt").
        corrupted[45] ^= 0x55;
        TrackingStream corruptStream = new TrackingStream(corrupted);
        ArchiveScanResult corruptResult = scanner.scan(corruptStream, generous);
        assertEquals(ArchiveScanResult.Status.REJECTED, corruptResult.status(), "corrupt payload");
        assertEquals(ArchiveScanResult.Reason.MALFORMED_ARCHIVE, corruptResult.reason(), "corrupt payload reason");
        assertTrue(corruptStream.closed, "corrupt stream closed");
    }

    private static void testFreshInputRetryAfterEveryFailureMode(ArchiveBudgetScanner scanner) throws IOException {
        byte[] goodZip = buildToyEpubLikeZip();
        ArchiveBudgetLimits goodLimits = new ArchiveBudgetLimits(goodZip.length, 5, 1024, 2048);

        // Trigger a rejection, a cancellation, a malformed archive, and a failing close on the same scanner.
        assertEquals(
                ArchiveScanResult.Status.REJECTED,
                scanner.scan(new TrackingStream(goodZip), new ArchiveBudgetLimits(goodZip.length - 1, 5, 1024, 2048)).status(),
                "setup rejection");
        assertEquals(
                ArchiveScanResult.Status.CANCELLED,
                scanner.scan(new TrackingStream(goodZip), goodLimits, () -> true).status(),
                "setup cancellation");
        assertEquals(
                ArchiveScanResult.Status.REJECTED,
                scanner.scan(new TrackingStream("bad".getBytes(StandardCharsets.UTF_8)), goodLimits).status(),
                "setup malformed");
        assertEquals(
                ArchiveScanResult.Status.IO_ERROR,
                scanner.scan(new TrackingStream(goodZip).failOnClose(), goodLimits).status(),
                "setup failing close");

        // Now retry on a fresh valid input stream with the same scanner instance.
        TrackingStream fresh = new TrackingStream(goodZip).withMaxChunk(11);
        ArchiveScanResult retry = scanner.scan(fresh, goodLimits);
        assertTrue(retry.isSuccess(), "retry on fresh valid input must succeed: " + retry);
        assertEquals((long) goodZip.length, retry.sourceBytesRead(), "retry sourceBytesRead");
        assertEquals(3, retry.completedEntryCount(), "retry completedEntryCount");
        assertTrue(fresh.closed, "fresh stream closed");
    }

    // --- Toy fixture builders (ordinary small text/bytes only) ---

    private static byte[] buildToyEpubLikeZip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            byte[] mimetype = "application/epub+zip".getBytes(StandardCharsets.UTF_8);
            ZipEntry mimeEntry = new ZipEntry("mimetype");
            mimeEntry.setMethod(ZipEntry.STORED);
            mimeEntry.setSize(mimetype.length);
            mimeEntry.setCompressedSize(mimetype.length);
            CRC32 crc = new CRC32();
            crc.update(mimetype);
            mimeEntry.setCrc(crc.getValue());
            zos.putNextEntry(mimeEntry);
            zos.write(mimetype);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("META-INF/"));
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry("OEBPS/ch1.xhtml"));
            zos.write("<html xmlns=\"http://www.w3.org/1999/xhtml\"><body><p>Hello Leaf.</p></body></html>"
                    .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    private static byte[] buildEmptyZip() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.finish();
        }
        return out.toByteArray();
    }

    private static byte[] buildSingleDeflatedZip(String name, byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry(name));
            zos.write(content);
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    private static byte[] buildSingleStoredZip(String name, byte[] content) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            ZipEntry entry = new ZipEntry(name);
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(content.length);
            entry.setCompressedSize(content.length);
            CRC32 crc = new CRC32();
            crc.update(content);
            entry.setCrc(crc.getValue());
            zos.putNextEntry(entry);
            zos.write(content);
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    private static byte[] buildTwoDeflatedEntriesZip(
            String nameA, byte[] contentA, String nameB, byte[] contentB) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry(nameA));
            zos.write(contentA);
            zos.closeEntry();

            zos.putNextEntry(new ZipEntry(nameB));
            zos.write(contentB);
            zos.closeEntry();
        }
        return out.toByteArray();
    }

    /**
     * Builds a normal single-entry DEFLATE ZIP with no data descriptor and patches the local
     * header's declared uncompressed size to a smaller value to verify actual-byte enforcement.
     */
    private static byte[] buildSingleDeflatedZipWithPatchedLocalUncompressedSize(
            String name, byte[] content, int falsifiedDeclaredSize) throws IOException {
        byte[] zip = buildSingleDeflatedZip(name, content);
        // Clear data descriptor flag (bit 3 in general purpose bit flag at offset 6..7)
        // so ZipInputStream reads the local header's uncompressed size field (offset 22..25).
        zip[6] = (byte) (zip[6] & ~0x08);
        zip[22] = (byte) (falsifiedDeclaredSize & 0xff);
        zip[23] = (byte) ((falsifiedDeclaredSize >>> 8) & 0xff);
        zip[24] = (byte) ((falsifiedDeclaredSize >>> 16) & 0xff);
        zip[25] = (byte) ((falsifiedDeclaredSize >>> 24) & 0xff);
        return zip;
    }

    private static String repeat(String unit, int count) {
        StringBuilder sb = new StringBuilder(unit.length() * count);
        for (int i = 0; i < count; i++) {
            sb.append(unit);
        }
        return sb.toString();
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = new byte[a.length + b.length];
        System.arraycopy(a, 0, result, 0, a.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    // --- Non-seekable tracking InputStream for testing ---

    @FunctionalInterface
    private interface ByteObserver {
        void onRead(int totalBytesRead);
    }

    private static final class TrackingStream extends InputStream {
        private final byte[] data;
        private int position;
        private int maxChunk = Integer.MAX_VALUE;
        private int failAfterBytes = -1;
        private boolean failOnClose;
        private ByteObserver observer;

        int readCalls;
        boolean closeAttempted;
        boolean closed;

        TrackingStream(byte[] data) {
            this.data = data;
        }

        TrackingStream withMaxChunk(int maxChunk) {
            this.maxChunk = maxChunk;
            return this;
        }

        TrackingStream failAfterBytes(int limit) {
            this.failAfterBytes = limit;
            return this;
        }

        TrackingStream failOnClose() {
            this.failOnClose = true;
            return this;
        }

        TrackingStream onBytesRead(ByteObserver observer) {
            this.observer = observer;
            return this;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n == -1 ? -1 : (one[0] & 0xff);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("stream already closed");
            }
            readCalls++;
            if (failAfterBytes >= 0 && position >= failAfterBytes) {
                throw new IOException("simulated read failure for " + SYNTHETIC_SOURCE);
            }
            if (position >= data.length) {
                return -1;
            }
            int availableBytes = data.length - position;
            int toCopy = Math.min(Math.min(len, maxChunk), availableBytes);
            if (failAfterBytes >= 0 && position + toCopy > failAfterBytes) {
                toCopy = failAfterBytes - position;
            }
            System.arraycopy(data, position, b, off, toCopy);
            position += toCopy;
            if (observer != null) {
                observer.onRead(position);
            }
            return toCopy;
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
            closeAttempted = true;
            closed = true;
            if (failOnClose) {
                throw new IOException("simulated close failure for " + SYNTHETIC_SOURCE);
            }
        }
    }

    // --- Minimal test harness ---

    @FunctionalInterface
    private interface TestCase {
        void run() throws Exception;
    }

    private static void run(String name, TestCase test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL " + name + ": " + t.getMessage());
            t.printStackTrace(System.out);
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("expected IllegalArgumentException");
    }
}
