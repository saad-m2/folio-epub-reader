package org.leafreader.diagnostic.budget;

import android.graphics.Bitmap;
import android.os.Build;
import android.os.Debug;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.leafreader.spike.archivebudget.ArchiveBudgetLimits;
import org.leafreader.spike.archivebudget.ArchiveBudgetScanner;
import org.leafreader.spike.archivebudget.ArchiveScanResult;
import org.leafreader.spike.archivebudget.CancellationSignal;
import org.leafreader.spike.imagebudget.EncodedImageBytes;
import org.leafreader.spike.imagebudget.GuardedImageDecodeResult;
import org.leafreader.spike.imagebudget.GuardedImageDecoder;
import org.leafreader.spike.imagebudget.ImageBudgetDecision;
import org.leafreader.spike.imagebudget.ImageBudgetLimits;
import org.leafreader.spike.imagebudget.ImageDimensions;
import org.leafreader.spike.imagebudget.ImageFullDecoder;
import org.leafreader.spike.imagebudget.android.BitmapFactoryImageAdapter;

/**
 * Deterministic in-memory runtime diagnostic for the A03 archive-budget scanner and A04
 * BitmapFactory image-budget adapter on a real Android device.
 *
 * <p>All fixtures are synthetic and generated in memory. No disk I/O, no logging, no persistence,
 * no permissions, and no sensitive values are emitted.</p>
 */
final class BudgetDiagnosticRunner {
    private static final List<String> EXPECTED_CHECKS = Arrays.asList(
            "archive_under_and_exact_cap",
            "archive_over_limits_rejected_and_stateless_retry",
            "archive_mid_scan_cancel_and_retry",
            "bitmap_factory_admits_valid_png",
            "bitmap_factory_rejects_oversized_zero_full_decode",
            "bitmap_factory_corrupt_empty_and_immutable_snapshot",
            "stream_extract_and_20_cycle_budget_retention");

    static final class CheckLine {
        final String id;
        final boolean passed;
        final String detail;

        CheckLine(String id, boolean passed, String detail) {
            this.id = id;
            this.passed = passed;
            this.detail = detail;
        }

        String format() {
            return (passed ? "PASS " : "FAIL ") + id + ": " + detail;
        }
    }

    static final class RunReport {
        final int apiLevel;
        final List<CheckLine> checks;
        final int passedCount;

        RunReport(int apiLevel, List<CheckLine> checks) {
            this.apiLevel = apiLevel;
            List<CheckLine> reported = new ArrayList<CheckLine>(checks);
            int count = 0;
            for (int i = 0; i < EXPECTED_CHECKS.size(); i++) {
                String id = EXPECTED_CHECKS.get(i);
                int matches = 0;
                boolean passed = false;
                for (int j = 0; j < checks.size(); j++) {
                    CheckLine line = checks.get(j);
                    if (id.equals(line.id)) {
                        matches++;
                        passed = line.passed;
                    }
                }
                if (matches == 0) {
                    reported.add(new CheckLine(id, false, "not executed"));
                } else if (matches == 1 && passed) {
                    count++;
                }
            }
            this.checks = java.util.Collections.unmodifiableList(reported);
            this.passedCount = count;
        }

        boolean allPassed() {
            return passedCount == EXPECTED_CHECKS.size() && checks.size() == EXPECTED_CHECKS.size();
        }

        String summaryLine() {
            return "STATUS: " + (allPassed() ? "PASS" : "FAIL")
                    + " (" + passedCount + "/" + EXPECTED_CHECKS.size() + ", API " + apiLevel + ")";
        }

        String formattedBody() {
            StringBuilder sb = new StringBuilder();
            sb.append("Android API: ").append(apiLevel).append('\n');
            sb.append("Scope: disposable A03/A04 resource-budget runtime check\n");
            sb.append("Data: synthetic in-memory fixtures only (no disk, no persistence)\n\n");
            for (int i = 0; i < checks.size(); i++) {
                sb.append(i + 1).append(". ").append(checks.get(i).format()).append('\n');
            }
            return sb.toString();
        }
    }

    RunReport runAll() {
        List<CheckLine> checks = new ArrayList<CheckLine>();
        checks.add(checkArchiveUnderAndExactCap());
        checks.add(checkArchiveOverLimitsRejectedAndStatelessRetry());
        checks.add(checkArchiveMidScanCancelAndRetry());
        checks.add(checkBitmapFactoryAdmitsValidPng());
        checks.add(checkBitmapFactoryRejectsOversizedZeroFullDecode());
        checks.add(checkBitmapFactoryCorruptEmptyAndImmutableSnapshot());
        checks.add(checkStreamExtractAndCycleBudgetRetention());
        return new RunReport(Build.VERSION.SDK_INT, checks);
    }

    // ---------------------------------------------------------------------
    // Check 1
    // ---------------------------------------------------------------------

    private CheckLine checkArchiveUnderAndExactCap() {
        final String id = "archive_under_and_exact_cap";
        try {
            byte[] zip = buildZip(new EntrySpec[] {
                    new EntrySpec("a.txt", repeat((byte) 'A', 8), false),
                    new EntrySpec("b.txt", repeat((byte) 'B', 5), false)
            });

            ArchiveBudgetScanner scanner = new ArchiveBudgetScanner();

            TrackingInputStream under = new TrackingInputStream(zip, 3);
            ArchiveBudgetLimits underLimits = new ArchiveBudgetLimits(
                    zip.length + 64L, 4, 16L, 32L);
            ArchiveScanResult underResult = scanner.scan(under, underLimits);
            boolean underOk = underResult.status() == ArchiveScanResult.Status.OK
                    && underResult.isSuccess()
                    && underResult.entryCount() == 2
                    && underResult.completedEntryCount() == 2
                    && underResult.totalExpandedBytes() == 13L
                    && underResult.sourceBytesRead() == (long) zip.length
                    && under.wasClosed();

            TrackingInputStream exact = new TrackingInputStream(zip, 2);
            ArchiveBudgetLimits exactLimits = new ArchiveBudgetLimits(
                    zip.length, 2, 8L, 13L);
            ArchiveScanResult exactResult = scanner.scan(exact, exactLimits);
            boolean exactOk = exactResult.status() == ArchiveScanResult.Status.OK
                    && exactResult.isSuccess()
                    && exactResult.entryCount() == 2
                    && exactResult.completedEntryCount() == 2
                    && exactResult.totalExpandedBytes() == 13L
                    && exactResult.sourceBytesRead() == (long) zip.length
                    && exact.wasClosed();

            boolean ok = underOk && exactOk;
            String detail = "under=" + statusName(underResult)
                    + " entries=" + underResult.completedEntryCount()
                    + " bytes=" + underResult.sourceBytesRead()
                    + " closed=" + under.wasClosed()
                    + ", exact=" + statusName(exactResult)
                    + " entries=" + exactResult.completedEntryCount()
                    + " bytes=" + exactResult.sourceBytesRead()
                    + " closed=" + exact.wasClosed();
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        }
    }
    // ---------------------------------------------------------------------
    // Check 2
    // ---------------------------------------------------------------------

    private CheckLine checkArchiveOverLimitsRejectedAndStatelessRetry() {
        final String id = "archive_over_limits_rejected_and_stateless_retry";
        try {
            byte[] zip = buildZip(new EntrySpec[] {
                    new EntrySpec("a.txt", repeat((byte) 'A', 8), false),
                    new EntrySpec("b.txt", repeat((byte) 'B', 5), false)
            });

            ArchiveBudgetScanner scanner = new ArchiveBudgetScanner();

            // Over archive-bytes cap (by 1) - must reject and close stream.
            TrackingInputStream overArchive = new TrackingInputStream(zip, 4);
            ArchiveScanResult overArchiveResult = scanner.scan(overArchive,
                    new ArchiveBudgetLimits(zip.length - 1L, 4, 16L, 32L));
            boolean overArchiveOk = overArchiveResult.status() == ArchiveScanResult.Status.REJECTED
                    && overArchiveResult.reason() == ArchiveScanResult.Reason.ARCHIVE_BYTES_EXCEEDED
                    && overArchive.wasClosed();

            // Over entry-count cap.
            TrackingInputStream overEntries = new TrackingInputStream(zip, 3);
            ArchiveScanResult overEntriesResult = scanner.scan(overEntries,
                    new ArchiveBudgetLimits(zip.length + 64L, 1, 16L, 32L));
            boolean overEntriesOk = overEntriesResult.status() == ArchiveScanResult.Status.REJECTED
                    && overEntriesResult.reason() == ArchiveScanResult.Reason.ENTRY_COUNT_EXCEEDED
                    && overEntries.wasClosed();

            // Over per-entry expanded cap (entry is 8 bytes, cap 7).
            TrackingInputStream overEntryExpanded = new TrackingInputStream(zip, 2);
            ArchiveScanResult overEntryExpandedResult = scanner.scan(overEntryExpanded,
                    new ArchiveBudgetLimits(zip.length + 64L, 4, 7L, 32L));
            boolean overEntryExpandedOk =
                    overEntryExpandedResult.status() == ArchiveScanResult.Status.REJECTED
                    && overEntryExpandedResult.reason() == ArchiveScanResult.Reason.ENTRY_EXPANDED_BYTES_EXCEEDED
                    && overEntryExpanded.wasClosed();

            // Unknown (-1) declared size must still be bounded by actual expanded bytes.
            byte[] unknownSizeZip = buildZip(new EntrySpec[] {
                    new EntrySpec("u.bin", repeat((byte) 'U', 10), true)
            });
            TrackingInputStream unknownSize = new TrackingInputStream(unknownSizeZip, 1);
            ArchiveScanResult unknownSizeResult = scanner.scan(unknownSize,
                    new ArchiveBudgetLimits(unknownSizeZip.length + 64L, 2, 8L, 32L));
            boolean unknownSizeOk = unknownSizeResult.status() == ArchiveScanResult.Status.REJECTED
                    && unknownSizeResult.reason() == ArchiveScanResult.Reason.ENTRY_EXPANDED_BYTES_EXCEEDED
                    && unknownSize.wasClosed();

            // Over total expanded cap (13 total, cap 12, per-entry cap 10 <= 12).
            TrackingInputStream overTotal = new TrackingInputStream(zip, 3);
            ArchiveScanResult overTotalResult = scanner.scan(overTotal,
                    new ArchiveBudgetLimits(zip.length + 64L, 4, 10L, 12L));
            boolean overTotalOk = overTotalResult.status() == ArchiveScanResult.Status.REJECTED
                    && overTotalResult.reason() == ArchiveScanResult.Reason.TOTAL_EXPANDED_BYTES_EXCEEDED
                    && overTotal.wasClosed();

            // Same scanner instance must accept a fresh valid archive immediately after rejections.
            TrackingInputStream fresh = new TrackingInputStream(zip, 2);
            ArchiveScanResult freshResult = scanner.scan(fresh,
                    new ArchiveBudgetLimits(zip.length + 64L, 4, 16L, 32L));
            boolean freshOk = freshResult.status() == ArchiveScanResult.Status.OK
                    && freshResult.isSuccess()
                    && fresh.wasClosed();

            boolean ok = overArchiveOk && overEntriesOk && overEntryExpandedOk
                    && unknownSizeOk && overTotalOk && freshOk;
            String detail = "overArchive=" + reasonName(overArchiveResult)
                    + " closed=" + overArchive.wasClosed()
                    + ", overEntries=" + reasonName(overEntriesResult)
                    + ", overEntry=" + reasonName(overEntryExpandedResult)
                    + ", unknownSize=" + reasonName(unknownSizeResult)
                    + ", overTotal=" + reasonName(overTotalResult)
                    + ", retry=" + statusName(freshResult);
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        }
    }
    // ---------------------------------------------------------------------
    // Check 3
    // ---------------------------------------------------------------------

    private CheckLine checkArchiveMidScanCancelAndRetry() {
        final String id = "archive_mid_scan_cancel_and_retry";
        try {
            byte[] zip = buildZip(new EntrySpec[] {
                    new EntrySpec("first.txt", repeat((byte) 'F', 64), false),
                    new EntrySpec("second.txt", repeat((byte) 'S', 64), false)
            });

            ArchiveBudgetScanner scanner = new ArchiveBudgetScanner();
            final AtomicBoolean cancel = new AtomicBoolean(false);
            // Flip cancellation after enough raw bytes have been served to be inside the scan
            // (past the first entry header/data boundary) but before completion.
            TrackingInputStream cancelling = new TrackingInputStream(zip, 2, 96, cancel);
            CancellationSignal signal = new CancellationSignal() {
                @Override
                public boolean isCancelled() {
                    return cancel.get();
                }
            };

            ArchiveScanResult cancelled = scanner.scan(cancelling,
                    new ArchiveBudgetLimits(zip.length + 64L, 8, 256L, 1024L), signal);

            boolean cancelledOk = cancelled.status() == ArchiveScanResult.Status.CANCELLED
                    && cancelled.reason() == ArchiveScanResult.Reason.CANCELLED
                    && !cancelled.isSuccess()
                    && cancelling.wasClosed()
                    && cancelling.cancelTriggerHit();

            // Same scanner instance must accept a fresh valid archive after cancellation.
            TrackingInputStream fresh = new TrackingInputStream(zip, 3);
            ArchiveScanResult freshResult = scanner.scan(fresh,
                    new ArchiveBudgetLimits(zip.length + 64L, 8, 256L, 1024L));
            boolean freshOk = freshResult.status() == ArchiveScanResult.Status.OK
                    && freshResult.isSuccess()
                    && fresh.wasClosed();

            boolean ok = cancelledOk && freshOk;
            String detail = "cancelled=" + statusName(cancelled)
                    + " reason=" + reasonName(cancelled)
                    + " closed=" + cancelling.wasClosed()
                    + " triggerHit=" + cancelling.cancelTriggerHit()
                    + ", retry=" + statusName(freshResult);
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        }
    }
    // ---------------------------------------------------------------------
    // Check 4
    // ---------------------------------------------------------------------

    private CheckLine checkBitmapFactoryAdmitsValidPng() {
        final String id = "bitmap_factory_admits_valid_png";
        Bitmap decoded = null;
        try {
            byte[] png = createPngBytes(16, 12, 0xFF336699);
            if (png == null || png.length == 0) {
                return new CheckLine(id, false, "failed to create synthetic PNG");
            }

            EncodedImageBytes encoded = EncodedImageBytes.copyOf(png);
            BitmapFactoryImageAdapter adapter = new BitmapFactoryImageAdapter();
            GuardedImageDecoder<Bitmap> decoder = adapter.createGuardedDecoder();

            GuardedImageDecodeResult<Bitmap> result = decoder.decode(encoded,
                    new ImageBudgetLimits(16, 12, 192));

            boolean ok = result.isDecoded()
                    && result.status() == GuardedImageDecodeResult.Status.DECODED
                    && result.fullDecodeAttempted()
                    && result.decision().isAdmitted()
                    && result.decision().reason() == ImageBudgetDecision.Reason.NONE
                    && result.decision().pixelCount() == 192L
                    && result.image() != null
                    && result.image().getWidth() == 16
                    && result.image().getHeight() == 12;

            decoded = result.image();
            String detail = "status=" + (result.status() == null ? "null" : result.status().name())
                    + " fullDecodeAttempted=" + result.fullDecodeAttempted()
                    + " reason=" + decisionReasonName(result)
                    + " dims=" + dimsName(result)
                    + " pixels=" + result.decision().pixelCount();
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            if (decoded != null && !decoded.isRecycled()) {
                decoded.recycle();
            }
        }
    }
    // ---------------------------------------------------------------------
    // Check 5
    // ---------------------------------------------------------------------

    private CheckLine checkBitmapFactoryRejectsOversizedZeroFullDecode() {
        final String id = "bitmap_factory_rejects_oversized_zero_full_decode";
        try {
            BitmapFactoryImageAdapter adapter = new BitmapFactoryImageAdapter();
            CountingFullDecoder counter = new CountingFullDecoder(adapter);
            GuardedImageDecoder<Bitmap> decoder = new GuardedImageDecoder<Bitmap>(adapter, counter);

            byte[] png1024 = createPngBytes(1024, 1024, 0xFF112233);
            if (png1024 == null || png1024.length == 0) {
                return new CheckLine(id, false, "failed to create 1024x1024 PNG");
            }
            GuardedImageDecodeResult<Bitmap> perAxis = decoder.decode(png1024,
                    new ImageBudgetLimits(256, 256, 65536));
            boolean perAxisOk = perAxis.status() == GuardedImageDecodeResult.Status.REJECTED
                    && !perAxis.fullDecodeAttempted()
                    && perAxis.image() == null
                    && (perAxis.decision().reason() == ImageBudgetDecision.Reason.WIDTH_EXCEEDED
                        || perAxis.decision().reason() == ImageBudgetDecision.Reason.HEIGHT_EXCEEDED
                        || perAxis.decision().reason() == ImageBudgetDecision.Reason.TOTAL_PIXELS_EXCEEDED)
                    && counter.count() == 0;

            byte[] png200 = createPngBytes(200, 200, 0xFF445566);
            if (png200 == null || png200.length == 0) {
                return new CheckLine(id, false, "failed to create 200x200 PNG");
            }
            GuardedImageDecodeResult<Bitmap> pixelOnly = decoder.decode(png200,
                    new ImageBudgetLimits(256, 256, 10000));
            boolean pixelOnlyOk = pixelOnly.status() == GuardedImageDecodeResult.Status.REJECTED
                    && !pixelOnly.fullDecodeAttempted()
                    && pixelOnly.image() == null
                    && pixelOnly.decision().reason() == ImageBudgetDecision.Reason.TOTAL_PIXELS_EXCEEDED
                    && pixelOnly.decision().pixelCount() == 40000L
                    && counter.count() == 0;

            boolean ok = perAxisOk && pixelOnlyOk;
            String detail = "perAxis=" + decisionReasonName(perAxis)
                    + " fullDecodeAttempted=" + perAxis.fullDecodeAttempted()
                    + " fullDecodeCalls=" + counter.count()
                    + ", pixelOnly=" + decisionReasonName(pixelOnly)
                    + " pixels=" + pixelOnly.decision().pixelCount()
                    + " fullDecodeCalls=" + counter.count();
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        }
    }
    // ---------------------------------------------------------------------
    // Check 6
    // ---------------------------------------------------------------------

    private CheckLine checkBitmapFactoryCorruptEmptyAndImmutableSnapshot() {
        final String id = "bitmap_factory_corrupt_empty_and_immutable_snapshot";
        Bitmap decoded = null;
        try {
            BitmapFactoryImageAdapter adapter = new BitmapFactoryImageAdapter();
            CountingFullDecoder counter = new CountingFullDecoder(adapter);
            GuardedImageDecoder<Bitmap> decoder = new GuardedImageDecoder<Bitmap>(adapter, counter);
            ImageBudgetLimits limits = new ImageBudgetLimits(64, 64, 4096);

            GuardedImageDecodeResult<Bitmap> emptyResult = decoder.decode(new byte[0], limits);
            boolean emptyOk = emptyResult.status() == GuardedImageDecodeResult.Status.REJECTED
                    && !emptyResult.fullDecodeAttempted()
                    && emptyResult.decision().reason() == ImageBudgetDecision.Reason.EMPTY_INPUT;

            byte[] validPng = createPngBytes(16, 12, 0xFF778899);
            if (validPng == null || validPng.length < 16) {
                return new CheckLine(id, false, "failed to create valid PNG for truncation case");
            }
            byte[] truncated = Arrays.copyOf(validPng, 12);
            GuardedImageDecodeResult<Bitmap> truncatedResult = decoder.decode(truncated, limits);
            boolean truncatedOk = truncatedResult.status() == GuardedImageDecodeResult.Status.REJECTED
                    && !truncatedResult.fullDecodeAttempted();

            byte[] randomBytes = new byte[] {
                    0x00, 0x13, 0x22, (byte) 0x90, 0x41, 0x42, 0x43, 0x44,
                    0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07
            };
            GuardedImageDecodeResult<Bitmap> randomResult = decoder.decode(randomBytes, limits);
            boolean randomOk = randomResult.status() == GuardedImageDecodeResult.Status.REJECTED
                    && !randomResult.fullDecodeAttempted();

            boolean zeroFullDecodeCalls = counter.count() == 0;

            // Immutable snapshot: mutate caller's array after snapshot; decoding the snapshot
            // must still produce the original valid image.
            byte[] mutable = createPngBytes(16, 12, 0xFFABCDEF);
            if (mutable == null || mutable.length == 0) {
                return new CheckLine(id, false, "failed to create PNG for snapshot case");
            }
            EncodedImageBytes snapshot = EncodedImageBytes.copyOf(mutable);
            Arrays.fill(mutable, (byte) 0x7F); // mutate caller-owned array after snapshot
            GuardedImageDecodeResult<Bitmap> snapshotResult =
                    adapter.createGuardedDecoder().decode(snapshot, new ImageBudgetLimits(16, 12, 192));
            boolean snapshotOk = snapshotResult.isDecoded()
                    && snapshotResult.fullDecodeAttempted()
                    && snapshotResult.image() != null
                    && snapshotResult.image().getWidth() == 16
                    && snapshotResult.image().getHeight() == 12;
            decoded = snapshotResult.image();

            boolean ok = emptyOk && truncatedOk && randomOk && zeroFullDecodeCalls && snapshotOk;
            String detail = "empty=" + decisionReasonName(emptyResult)
                    + ", truncated=" + decisionReasonName(truncatedResult)
                    + ", random=" + decisionReasonName(randomResult)
                    + ", fullDecodeCalls=" + counter.count()
                    + ", snapshotDecoded=" + snapshotResult.isDecoded()
                    + ", dims=" + dimsName(snapshotResult);
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            if (decoded != null && !decoded.isRecycled()) {
                decoded.recycle();
            }
        }
    }
    // ---------------------------------------------------------------------
    // Check 7
    // ---------------------------------------------------------------------

    private CheckLine checkStreamExtractAndCycleBudgetRetention() {
        final String id = "stream_extract_and_20_cycle_budget_retention";
        final int cycles = 20;
        try {
            byte[] pngBytes = createPngBytes(32, 32, 0xFF55AA77);
            if (pngBytes == null || pngBytes.length == 0) {
                return new CheckLine(id, false, "failed to create 32x32 PNG");
            }
            byte[] zipBytes = buildZip(new EntrySpec[] {
                    new EntrySpec("cover.png", pngBytes, false)
            });

            ArchiveBudgetLimits scanLimits = new ArchiveBudgetLimits(
                    zipBytes.length + 256L,
                    4,
                    (long) pngBytes.length + 256L,
                    (long) pngBytes.length + 256L);
            ImageBudgetLimits imageLimits = new ImageBudgetLimits(64, 64, 4096);
            BitmapFactoryImageAdapter adapter = new BitmapFactoryImageAdapter();
            GuardedImageDecoder<Bitmap> decoder = adapter.createGuardedDecoder();
            ArchiveBudgetScanner scanner = new ArchiveBudgetScanner();

            long nativeHeapBefore = Debug.getNativeHeapAllocatedSize();
            int passedCycles = 0;
            String lastFailure = "";

            for (int i = 0; i < cycles; i++) {
                TrackingInputStream scanStream = new TrackingInputStream(zipBytes, 3);
                ArchiveScanResult scanResult = scanner.scan(scanStream, scanLimits);
                if (scanResult.status() != ArchiveScanResult.Status.OK
                        || !scanResult.isSuccess()
                        || !scanStream.wasClosed()) {
                    lastFailure = "scan@" + i + ":" + statusName(scanResult);
                    break;
                }

                byte[] extracted = extractSingleEntryBounded(zipBytes, 3,
                        (long) pngBytes.length + 512L);
                if (extracted == null || extracted.length == 0) {
                    lastFailure = "extract@" + i;
                    break;
                }

                EncodedImageBytes encoded = EncodedImageBytes.copyOf(extracted);
                GuardedImageDecodeResult<Bitmap> decodeResult = decoder.decode(encoded, imageLimits);
                Bitmap bitmap = decodeResult.image();
                boolean decodedOk = decodeResult.isDecoded()
                        && decodeResult.fullDecodeAttempted()
                        && bitmap != null
                        && bitmap.getWidth() == 32
                        && bitmap.getHeight() == 32;
                if (bitmap != null && !bitmap.isRecycled()) {
                    bitmap.recycle();
                }
                if (!decodedOk) {
                    lastFailure = "decode@" + i + ":" + decisionReasonName(decodeResult);
                    break;
                }
                passedCycles++;
            }

            long nativeHeapAfter = Debug.getNativeHeapAllocatedSize();
            boolean ok = passedCycles == cycles && lastFailure.isEmpty();
            String detail = "cycles=" + passedCycles + "/" + cycles
                    + " nativeHeapBefore=" + nativeHeapBefore
                    + "B nativeHeapAfter=" + nativeHeapAfter + "B";
            if (!lastFailure.isEmpty()) {
                detail = detail + " lastFailure=" + lastFailure;
            }
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        }
    }
    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static byte[] createPngBytes(int width, int height, int argbColor) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            bitmap.eraseColor(argbColor);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            boolean compressed = bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
            if (!compressed) {
                return new byte[0];
            }
            return output.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    private static final class EntrySpec {
        final String name;
        final byte[] data;
        final boolean unknownSize;

        EntrySpec(String name, byte[] data, boolean unknownSize) {
            this.name = name;
            this.data = data;
            this.unknownSize = unknownSize;
        }
    }

    private static byte[] buildZip(EntrySpec[] entries) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            ZipOutputStream zip = new ZipOutputStream(bytes);
            try {
                byte[] buffer = new byte[256];
                for (int i = 0; i < entries.length; i++) {
                    EntrySpec spec = entries[i];
                    ZipEntry entry = new ZipEntry(spec.name);
                    if (!spec.unknownSize) {
                        entry.setSize(spec.data.length);
                        // CRC is required for STORED; for DEFLATED ZipOutputStream computes when unknown.
                        // Use DEFLATED (default) and let ZipOutputStream write data descriptor if needed.
                        // Setting size only is allowed for DEFLATED in modern Java; to be safe, set crc/size/method.
                        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                        crc.update(spec.data);
                        entry.setCrc(crc.getValue());
                        entry.setMethod(ZipEntry.DEFLATED);
                    } else {
                        // Leave size/crc/compressedSize unknown (-1) to force data-descriptor path.
                        entry.setMethod(ZipEntry.DEFLATED);
                    }
                    zip.putNextEntry(entry);
                    int offset = 0;
                    while (offset < spec.data.length) {
                        int len = Math.min(buffer.length, spec.data.length - offset);
                        zip.write(spec.data, offset, len);
                        offset += len;
                    }
                    zip.closeEntry();
                }
            } finally {
                zip.close();
            }
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException("zip build failed");
        }
    }

    private static byte[] repeat(byte value, int count) {
        byte[] out = new byte[count];
        for (int i = 0; i < count; i++) {
            out[i] = value;
        }
        return out;
    }

    private static byte[] extractSingleEntryBounded(byte[] zipBytes, int chunkSize, long maxEntryBytes) {
        TrackingInputStream source = new TrackingInputStream(zipBytes, chunkSize);
        java.util.zip.ZipInputStream zip = null;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            zip = new java.util.zip.ZipInputStream(source);
            ZipEntry entry = zip.getNextEntry();
            if (entry == null) {
                return null;
            }
            byte[] buffer = new byte[512];
            long total = 0L;
            while (true) {
                int read = zip.read(buffer, 0, buffer.length);
                if (read == -1) {
                    break;
                }
                if (read == 0) {
                    continue;
                }
                total += (long) read;
                if (total > maxEntryBytes) {
                    return null;
                }
                out.write(buffer, 0, read);
            }
            zip.closeEntry();
            // Drain not required for extraction proof; close to release.
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                    // ignore close failure in diagnostic helper
                }
            } else {
                try {
                    source.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }
    }

    private static String statusName(ArchiveScanResult result) {
        if (result == null || result.status() == null) {
            return "NULL";
        }
        return result.status().name();
    }

    private static String reasonName(ArchiveScanResult result) {
        if (result == null || result.reason() == null) {
            return "NULL";
        }
        return result.reason().name();
    }

    private static String decisionReasonName(GuardedImageDecodeResult<?> result) {
        if (result == null || result.decision() == null || result.decision().reason() == null) {
            return "NULL";
        }
        return result.decision().reason().name();
    }

    private static String dimsName(GuardedImageDecodeResult<?> result) {
        if (result == null || result.decision() == null || result.decision().dimensions() == null) {
            return "unknown";
        }
        ImageDimensions d = result.decision().dimensions();
        return d.width() + "x" + d.height();
    }

    /**
     * Non-seekable, chunk-limited InputStream over an in-memory byte array.
     *
     * <p>Optionally flips a cancellation flag once a configured number of bytes have been served,
     * allowing deterministic mid-scan cancellation checks.</p>
     */
    private static final class TrackingInputStream extends InputStream {
        private final byte[] data;
        private final int chunkSize;
        private final int cancelAfterBytes;
        private final AtomicBoolean cancelFlag;
        private int position;
        private boolean closed;
        private boolean cancelTriggerHit;

        TrackingInputStream(byte[] data, int chunkSize) {
            this(data, chunkSize, Integer.MAX_VALUE, null);
        }

        TrackingInputStream(byte[] data, int chunkSize, int cancelAfterBytes, AtomicBoolean cancelFlag) {
            this.data = data;
            this.chunkSize = chunkSize <= 0 ? 1 : chunkSize;
            this.cancelAfterBytes = cancelAfterBytes;
            this.cancelFlag = cancelFlag;
        }

        boolean wasClosed() {
            return closed;
        }

        boolean cancelTriggerHit() {
            return cancelTriggerHit;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            if (n == -1) {
                return -1;
            }
            return one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (closed) {
                throw new IOException("stream closed");
            }
            if (length == 0) {
                return 0;
            }
            if (position >= data.length) {
                return -1;
            }
            int remaining = data.length - position;
            int n = Math.min(length, Math.min(chunkSize, remaining));
            System.arraycopy(data, position, buffer, offset, n);
            position += n;
            if (cancelFlag != null && !cancelTriggerHit && position >= cancelAfterBytes) {
                cancelTriggerHit = true;
                cancelFlag.set(true);
            }
            return n;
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
            closed = true;
            super.close();
        }
    }

    /**
     * Counting full-decoder wrapper. The guarded decoder should never invoke this on rejected
     * preflight cases.
     */
    private static final class CountingFullDecoder implements ImageFullDecoder<Bitmap> {
        private final BitmapFactoryImageAdapter delegate;
        private final AtomicInteger calls = new AtomicInteger(0);

        CountingFullDecoder(BitmapFactoryImageAdapter delegate) {
            this.delegate = delegate;
        }

        int count() {
            return calls.get();
        }

        @Override
        public Bitmap decode(EncodedImageBytes imageBytes, ImageDimensions expectedDimensions) {
            calls.incrementAndGet();
            return delegate.decode(imageBytes, expectedDimensions);
        }
    }
}