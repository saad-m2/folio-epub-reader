package org.leafreader.spike.imagebudget;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * Host-independent plain-JVM test suite for {@link ImageBudgetEvaluator} and
 * {@link GuardedImageDecoder}.
 *
 * <p>Uses only benign ordinary tiny synthetic fixtures (solid-color in-memory PNG/GIF images and
 * short non-image/truncated byte arrays) with deliberately small toy limits. No external test
 * runner, no custom binary image header parser, no exploit payloads, and no Android runtime
 * dependencies.</p>
 */
public final class ImageBudgetProofTest {
    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        run("limitsValidation", ImageBudgetProofTest::testLimitsValidation);
        run("dimensionsValidationAndOverflowSafeMath",
                ImageBudgetProofTest::testDimensionsValidationAndOverflowSafeMath);
        run("exactPositiveAdmissionAtLimits", ImageBudgetProofTest::testExactPositiveAdmissionAtLimits);
        run("perAxisWidthAndHeightRejection", ImageBudgetProofTest::testPerAxisWidthAndHeightRejection);
        run("totalPixelsRejectionWithinAxisLimits",
                ImageBudgetProofTest::testTotalPixelsRejectionWithinAxisLimits);
        run("int32OverflowDimensionsRejectedWithoutFullDecode",
                ImageBudgetProofTest::testInt32OverflowDimensionsRejectedWithoutFullDecode);
        run("int64OverflowDimensionsFailClosed",
                ImageBudgetProofTest::testInt64OverflowDimensionsFailClosed);
        run("failClosedOnUnknownZeroNegativeAndFailedMetadata",
                ImageBudgetProofTest::testFailClosedOnUnknownZeroNegativeAndFailedMetadata);
        run("failClosedOnNullAndEmptyInputs", ImageBudgetProofTest::testFailClosedOnNullAndEmptyInputs);
        run("syntheticPngAndGifAdmissionAndRejectionViaImageIO",
                ImageBudgetProofTest::testSyntheticPngAndGifAdmissionAndRejectionViaImageIO);
        run("corruptedAndTruncatedBytesRejectedViaImageIO",
                ImageBudgetProofTest::testCorruptedAndTruncatedBytesRejectedViaImageIO);
        run("sameBytesBindingResistsCallerAndProberMutation",
                ImageBudgetProofTest::testSameBytesBindingResistsCallerAndProberMutation);
        run("fullDecodeFailureAfterAdmissionFailsClosedAndRecovers",
                ImageBudgetProofTest::testFullDecodeFailureAfterAdmissionFailsClosedAndRecovers);

        System.out.println("ImageBudgetProofTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testLimitsValidation() {
        expectIllegalArgument(() -> new ImageBudgetLimits(0, 10, 100));
        expectIllegalArgument(() -> new ImageBudgetLimits(-1, 10, 100));
        expectIllegalArgument(() -> new ImageBudgetLimits(10, 0, 100));
        expectIllegalArgument(() -> new ImageBudgetLimits(10, -5, 100));
        expectIllegalArgument(() -> new ImageBudgetLimits(10, 10, 0));
        expectIllegalArgument(() -> new ImageBudgetLimits(10, 10, -10));

        ImageBudgetLimits valid = new ImageBudgetLimits(8, 6, 48);
        assertEquals(8, valid.maxWidth(), "maxWidth");
        assertEquals(6, valid.maxHeight(), "maxHeight");
        assertEquals(48L, valid.maxPixels(), "maxPixels");
    }

    private static void testDimensionsValidationAndOverflowSafeMath() {
        expectIllegalArgument(() -> new ImageDimensions(0, 1));
        expectIllegalArgument(() -> new ImageDimensions(1, 0));
        expectIllegalArgument(() -> new ImageDimensions(-1, 4));
        expectIllegalArgument(() -> new ImageDimensions(4, -1));
        expectIllegalArgument(() -> ImageDimensions.checkedPixelCount(0L, 10L));
        expectIllegalArgument(() -> ImageDimensions.checkedPixelCount(10L, -2L));

        // 50_000 * 50_000 overflows 32-bit signed int (wraps negative), must stay exact in long.
        ImageDimensions wide = new ImageDimensions(50_000, 50_000);
        assertEquals(2_500_000_000L, wide.pixelCount(), "50000x50000 pixelCount");

        // Integer.MAX_VALUE^2 fits in positive 64-bit signed long without overflow.
        ImageDimensions maxIntDims = new ImageDimensions(Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertEquals(4_611_686_014_132_420_609L, maxIntDims.pixelCount(), "MAX_INT^2 pixelCount");

        // 64-bit overflow must throw ArithmeticException rather than wrapping.
        expectArithmeticException(() -> ImageDimensions.checkedPixelCount(Long.MAX_VALUE, 2L));
    }

    private static void testExactPositiveAdmissionAtLimits() {
        ImageBudgetLimits limits = new ImageBudgetLimits(16, 12, 192);
        AtomicInteger decodeCalls = new AtomicInteger();
        GuardedImageDecoder<String> decoder = new GuardedImageDecoder<>(
                bytes -> ImageMetadataProbeResult.fromRawBounds(16, 12),
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "decoded-" + dims;
                });

        GuardedImageDecodeResult<String> result = decoder.decode(new byte[] {1, 2, 3}, limits);
        assertTrue(result.isDecoded(), "exact limit should decode");
        assertEquals(GuardedImageDecodeResult.Status.DECODED, result.status(), "status");
        assertTrue(result.fullDecodeAttempted(), "fullDecodeAttempted");
        assertEquals(ImageBudgetDecision.Status.ADMITTED, result.decision().status(), "decision status");
        assertEquals(ImageBudgetDecision.Reason.NONE, result.decision().reason(), "decision reason");
        assertEquals(new ImageDimensions(16, 12), result.decision().dimensions(), "dimensions");
        assertEquals(192L, result.decision().pixelCount(), "pixelCount");
        assertEquals("decoded-16x12", result.image(), "decoded payload");
        assertEquals(1, decodeCalls.get(), "full decode called once");
    }

    private static void testPerAxisWidthAndHeightRejection() {
        ImageBudgetLimits limits = new ImageBudgetLimits(16, 12, 1_000);
        AtomicInteger decodeCalls = new AtomicInteger();

        GuardedImageDecoder<String> wideDecoder = new GuardedImageDecoder<>(
                bytes -> ImageMetadataProbeResult.fromRawBounds(17, 4),
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "unexpected";
                });
        GuardedImageDecodeResult<String> wideResult = wideDecoder.decode(new byte[] {1}, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, wideResult.status(), "wide rejected");
        assertFalse(wideResult.fullDecodeAttempted(), "wide must not attempt decode");
        assertEquals(ImageBudgetDecision.Reason.WIDTH_EXCEEDED, wideResult.decision().reason(), "reason");
        assertEquals(68L, wideResult.decision().pixelCount(), "wide pixelCount");
        assertEquals(0, decodeCalls.get(), "zero decode calls on width rejection");

        GuardedImageDecoder<String> tallDecoder = new GuardedImageDecoder<>(
                bytes -> ImageMetadataProbeResult.fromRawBounds(4, 13),
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "unexpected";
                });
        GuardedImageDecodeResult<String> tallResult = tallDecoder.decode(new byte[] {1}, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, tallResult.status(), "tall rejected");
        assertFalse(tallResult.fullDecodeAttempted(), "tall must not attempt decode");
        assertEquals(ImageBudgetDecision.Reason.HEIGHT_EXCEEDED, tallResult.decision().reason(), "reason");
        assertEquals(52L, tallResult.decision().pixelCount(), "tall pixelCount");
        assertEquals(0, decodeCalls.get(), "zero decode calls on height rejection");
    }

    private static void testTotalPixelsRejectionWithinAxisLimits() {
        // Allows wide 10x4 (40 px) and tall 4x10 (40 px), rejects 7x6 (42 px) even though both
        // axes are <= 10.
        ImageBudgetLimits limits = new ImageBudgetLimits(10, 10, 40);
        AtomicInteger decodeCalls = new AtomicInteger();

        GuardedImageDecoder<String> okWide = new GuardedImageDecoder<>(
                bytes -> ImageMetadataProbeResult.fromRawBounds(10, 4),
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "ok";
                });
        assertTrue(okWide.decode(new byte[] {1}, limits).isDecoded(), "10x4 admitted");
        assertEquals(1, decodeCalls.get(), "10x4 decoded once");

        GuardedImageDecoder<String> okTall = new GuardedImageDecoder<>(
                bytes -> ImageMetadataProbeResult.fromRawBounds(4, 10),
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "ok";
                });
        assertTrue(okTall.decode(new byte[] {1}, limits).isDecoded(), "4x10 admitted");
        assertEquals(2, decodeCalls.get(), "4x10 decoded once");

        GuardedImageDecoder<String> overPixels = new GuardedImageDecoder<>(
                bytes -> ImageMetadataProbeResult.fromRawBounds(7, 6),
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "unexpected";
                });
        GuardedImageDecodeResult<String> rejected = overPixels.decode(new byte[] {1}, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, rejected.status(), "7x6 rejected");
        assertFalse(rejected.fullDecodeAttempted(), "7x6 must not attempt decode");
        assertEquals(ImageBudgetDecision.Reason.TOTAL_PIXELS_EXCEEDED, rejected.decision().reason(), "reason");
        assertEquals(42L, rejected.decision().pixelCount(), "7x6 pixelCount");
        assertEquals(2, decodeCalls.get(), "full decode not called for 7x6");
    }

    private static void testInt32OverflowDimensionsRejectedWithoutFullDecode() {
        // 50_000 * 50_000 = 2_500_000_000 > Integer.MAX_VALUE; naive 32-bit multiplication wraps
        // to -1_794_967_296 and would falsely pass `pixels <= maxPixels`.
        ImageBudgetLimits limits = new ImageBudgetLimits(100_000, 100_000, 1_000_000L);
        AtomicInteger decodeCalls = new AtomicInteger();
        GuardedImageDecoder<String> decoder = new GuardedImageDecoder<>(
                bytes -> ImageMetadataProbeResult.fromRawBounds(50_000, 50_000),
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "unexpected";
                });

        GuardedImageDecodeResult<String> result = decoder.decode(new byte[] {1}, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, result.status(), "overflow-prone rejected");
        assertFalse(result.fullDecodeAttempted(), "must not attempt decode");
        assertEquals(ImageBudgetDecision.Reason.TOTAL_PIXELS_EXCEEDED, result.decision().reason(), "reason");
        assertEquals(2_500_000_000L, result.decision().pixelCount(), "exact 64-bit pixelCount");
        assertEquals(0, decodeCalls.get(), "zero decode calls");
    }

    private static void testInt64OverflowDimensionsFailClosed() {
        ImageBudgetEvaluator evaluator = new ImageBudgetEvaluator();
        ImageBudgetLimits limits = new ImageBudgetLimits(1_000, 1_000, Long.MAX_VALUE);

        ImageBudgetDecision decision = evaluator.evaluateDimensions(Long.MAX_VALUE, 2L, limits);
        assertFalse(decision.isAdmitted(), "long overflow must fail closed");
        assertEquals(ImageBudgetDecision.Reason.PIXEL_COUNT_OVERFLOW, decision.reason(), "reason");
        assertEquals(-1L, decision.pixelCount(), "pixelCount unavailable on overflow");
        assertNull(decision.dimensions(), "dimensions null when non-representable");

        ImageBudgetDecision zeroWidth = evaluator.evaluateDimensions(0L, 10L, limits);
        assertEquals(ImageBudgetDecision.Reason.NON_POSITIVE_DIMENSIONS, zeroWidth.reason(), "zero width");

        ImageBudgetDecision negHeight = evaluator.evaluateDimensions(10L, -1L, limits);
        assertEquals(ImageBudgetDecision.Reason.NON_POSITIVE_DIMENSIONS, negHeight.reason(), "neg height");
    }

    private static void testFailClosedOnUnknownZeroNegativeAndFailedMetadata() {
        ImageBudgetLimits limits = new ImageBudgetLimits(64, 64, 4096);
        AtomicInteger decodeCalls = new AtomicInteger();

        ImageBoundsProber[] unknownProbers = new ImageBoundsProber[] {
                bytes -> ImageMetadataProbeResult.fromRawBounds(-1, -1),
                bytes -> ImageMetadataProbeResult.fromRawBounds(0, 8),
                bytes -> ImageMetadataProbeResult.fromRawBounds(8, 0),
                bytes -> ImageMetadataProbeResult.fromRawBounds(-4, 8),
                bytes -> ImageMetadataProbeResult.fromRawBounds(8, -4),
                bytes -> ImageMetadataProbeResult.unknown(),
                bytes -> null
        };

        for (int i = 0; i < unknownProbers.length; i++) {
            GuardedImageDecoder<String> decoder = new GuardedImageDecoder<>(
                    unknownProbers[i],
                    (bytes, dims) -> {
                        decodeCalls.incrementAndGet();
                        return "unexpected";
                    });
            GuardedImageDecodeResult<String> result = decoder.decode(new byte[] {1, 2}, limits);
            assertEquals(GuardedImageDecodeResult.Status.REJECTED, result.status(),
                    "unknown case " + i + " rejected");
            assertEquals(ImageBudgetDecision.Reason.UNKNOWN_METADATA, result.decision().reason(),
                    "unknown case " + i + " reason");
            assertFalse(result.fullDecodeAttempted(), "unknown case " + i + " no decode");
        }

        String secretDetail = "secret-path-/private/book/cover.png";
        ImageBoundsProber[] failedProbers = new ImageBoundsProber[] {
                bytes -> ImageMetadataProbeResult.failed(),
                bytes -> {
                    throw new IOException(secretDetail);
                },
                bytes -> {
                    throw new IllegalStateException(secretDetail);
                }
        };

        for (int i = 0; i < failedProbers.length; i++) {
            GuardedImageDecoder<String> decoder = new GuardedImageDecoder<>(
                    failedProbers[i],
                    (bytes, dims) -> {
                        decodeCalls.incrementAndGet();
                        return "unexpected";
                    });
            GuardedImageDecodeResult<String> result = decoder.decode(new byte[] {1, 2}, limits);
            assertEquals(GuardedImageDecodeResult.Status.REJECTED, result.status(),
                    "failed case " + i + " rejected");
            assertEquals(ImageBudgetDecision.Reason.METADATA_PROBE_FAILED, result.decision().reason(),
                    "failed case " + i + " reason");
            assertFalse(result.fullDecodeAttempted(), "failed case " + i + " no decode");
            assertFalse(result.toString().contains(secretDetail),
                    "diagnostics must not leak raw exception text");
        }

        assertEquals(0, decodeCalls.get(), "zero full decode calls across all unknown/failed cases");
    }

    private static void testFailClosedOnNullAndEmptyInputs() {
        ImageBudgetLimits limits = new ImageBudgetLimits(16, 16, 256);
        AtomicInteger probeCalls = new AtomicInteger();
        AtomicInteger decodeCalls = new AtomicInteger();

        GuardedImageDecoder<String> decoder = new GuardedImageDecoder<>(
                bytes -> {
                    probeCalls.incrementAndGet();
                    return ImageMetadataProbeResult.fromRawBounds(4, 4);
                },
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return "unexpected";
                });

        GuardedImageDecodeResult<String> nullBytes = decoder.decode((byte[]) null, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, nullBytes.status(), "null byte[] rejected");
        assertEquals(ImageBudgetDecision.Reason.EMPTY_INPUT, nullBytes.decision().reason(), "reason");

        GuardedImageDecodeResult<String> emptyBytes = decoder.decode(new byte[0], limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, emptyBytes.status(), "empty byte[] rejected");
        assertEquals(ImageBudgetDecision.Reason.EMPTY_INPUT, emptyBytes.decision().reason(), "reason");

        GuardedImageDecodeResult<String> nullSnapshot = decoder.decode((EncodedImageBytes) null, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, nullSnapshot.status(), "null snapshot rejected");
        assertEquals(ImageBudgetDecision.Reason.EMPTY_INPUT, nullSnapshot.decision().reason(), "reason");

        GuardedImageDecodeResult<String> emptySnapshot = decoder.decode(EncodedImageBytes.copyOf(new byte[0]), limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, emptySnapshot.status(), "empty snapshot rejected");
        assertEquals(ImageBudgetDecision.Reason.EMPTY_INPUT, emptySnapshot.decision().reason(), "reason");

        assertEquals(0, probeCalls.get(), "probe not called on empty input");
        assertEquals(0, decodeCalls.get(), "decode not called on empty input");
    }

    private static void testSyntheticPngAndGifAdmissionAndRejectionViaImageIO() throws IOException {
        byte[] png8x6 = createSyntheticImage("png", 8, 6);
        byte[] png16x10 = createSyntheticImage("png", 16, 10);
        byte[] gif6x4 = createSyntheticImage("gif", 6, 4);

        AtomicInteger decodeCalls = new AtomicInteger();
        GuardedImageDecoder<BufferedImage> decoder = new GuardedImageDecoder<>(
                ImageBudgetProofTest::probeBoundsWithImageIO,
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return decodeWithImageIO(bytes, dims);
                });

        // 8x6 PNG admitted at exact bounds/pixel cap (48 pixels).
        GuardedImageDecodeResult<BufferedImage> admittedPng =
                decoder.decode(png8x6, new ImageBudgetLimits(8, 6, 48));
        assertTrue(admittedPng.isDecoded(), "8x6 PNG admitted");
        assertEquals(1, decodeCalls.get(), "full decode called once for admitted PNG");
        assertEquals(8, admittedPng.image().getWidth(), "decoded PNG width");
        assertEquals(6, admittedPng.image().getHeight(), "decoded PNG height");

        // 6x4 GIF admitted under generous toy limits.
        GuardedImageDecodeResult<BufferedImage> admittedGif =
                decoder.decode(gif6x4, new ImageBudgetLimits(8, 6, 48));
        assertTrue(admittedGif.isDecoded(), "6x4 GIF admitted");
        assertEquals(2, decodeCalls.get(), "full decode called once for admitted GIF");
        assertEquals(6, admittedGif.image().getWidth(), "decoded GIF width");
        assertEquals(4, admittedGif.image().getHeight(), "decoded GIF height");

        // 16x10 PNG rejected by total pixel cap (160 > 100); full decode NOT invoked.
        GuardedImageDecodeResult<BufferedImage> rejectedPixels =
                decoder.decode(png16x10, new ImageBudgetLimits(16, 10, 100));
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, rejectedPixels.status(), "16x10 rejected");
        assertEquals(ImageBudgetDecision.Reason.TOTAL_PIXELS_EXCEEDED,
                rejectedPixels.decision().reason(), "total pixels reason");
        assertEquals(160L, rejectedPixels.decision().pixelCount(), "16x10 pixelCount");
        assertFalse(rejectedPixels.fullDecodeAttempted(), "no decode attempt");
        assertNull(rejectedPixels.image(), "no image returned");
        assertEquals(2, decodeCalls.get(), "full decode count unchanged after pixel rejection");

        // 16x10 PNG rejected by width cap (16 > 12); full decode NOT invoked.
        GuardedImageDecodeResult<BufferedImage> rejectedWidth =
                decoder.decode(png16x10, new ImageBudgetLimits(12, 20, 500));
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, rejectedWidth.status(), "width rejected");
        assertEquals(ImageBudgetDecision.Reason.WIDTH_EXCEEDED,
                rejectedWidth.decision().reason(), "width reason");
        assertFalse(rejectedWidth.fullDecodeAttempted(), "no decode attempt");
        assertEquals(2, decodeCalls.get(), "full decode count unchanged after width rejection");
    }

    private static void testCorruptedAndTruncatedBytesRejectedViaImageIO() throws IOException {
        byte[] notAnImage = "not an image payload".getBytes(StandardCharsets.UTF_8);
        byte[] validPng = createSyntheticImage("png", 8, 6);
        byte[] truncatedPng = Arrays.copyOf(validPng, 12); // PNG signature + partial IHDR only

        AtomicInteger decodeCalls = new AtomicInteger();
        GuardedImageDecoder<BufferedImage> decoder = new GuardedImageDecoder<>(
                ImageBudgetProofTest::probeBoundsWithImageIO,
                (bytes, dims) -> {
                    decodeCalls.incrementAndGet();
                    return decodeWithImageIO(bytes, dims);
                });

        ImageBudgetLimits limits = new ImageBudgetLimits(64, 64, 4096);

        GuardedImageDecodeResult<BufferedImage> nonImageResult = decoder.decode(notAnImage, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, nonImageResult.status(), "non-image rejected");
        assertFalse(nonImageResult.fullDecodeAttempted(), "no decode on non-image");

        GuardedImageDecodeResult<BufferedImage> truncatedResult = decoder.decode(truncatedPng, limits);
        assertEquals(GuardedImageDecodeResult.Status.REJECTED, truncatedResult.status(), "truncated rejected");
        assertFalse(truncatedResult.fullDecodeAttempted(), "no decode on truncated PNG");

        assertEquals(0, decodeCalls.get(), "zero full decode calls on malformed/truncated inputs");
    }

    private static void testSameBytesBindingResistsCallerAndProberMutation() throws IOException {
        byte[] original4x4 = createSyntheticImage("png", 4, 4);
        byte[] expectedCopy = Arrays.copyOf(original4x4, original4x4.length);
        byte[] mutableCallerArray = Arrays.copyOf(original4x4, original4x4.length);
        byte[] replacement16x16 = createSyntheticImage("png", 16, 16);

        AtomicReference<byte[]> bytesSeenByDecoder = new AtomicReference<>();

        GuardedImageDecoder<BufferedImage> decoder = new GuardedImageDecoder<>(
                snapshot -> {
                    // Simulate hostile or concurrent mutation of the caller's original byte[]
                    // during preflight.
                    Arrays.fill(mutableCallerArray, (byte) 0x55);
                    if (replacement16x16.length >= mutableCallerArray.length) {
                        System.arraycopy(replacement16x16, 0, mutableCallerArray, 0, mutableCallerArray.length);
                    }
                    // Also mutate the defensive array copy returned by snapshot.toByteArray().
                    byte[] proberCopy = snapshot.toByteArray();
                    Arrays.fill(proberCopy, (byte) 0x22);
                    return probeBoundsWithImageIO(snapshot);
                },
                (snapshot, dims) -> {
                    bytesSeenByDecoder.set(snapshot.toByteArray());
                    return decodeWithImageIO(snapshot, dims);
                });

        GuardedImageDecodeResult<BufferedImage> result =
                decoder.decode(mutableCallerArray, new ImageBudgetLimits(4, 4, 16));
        assertTrue(result.isDecoded(), "original 4x4 snapshot should decode cleanly");
        assertTrue(Arrays.equals(expectedCopy, bytesSeenByDecoder.get()),
                "full decoder must receive exact preflighted bytes");
        assertEquals(4, result.image().getWidth(), "decoded width remains 4");
        assertEquals(4, result.image().getHeight(), "decoded height remains 4");
    }

    private static void testFullDecodeFailureAfterAdmissionFailsClosedAndRecovers() throws IOException {
        byte[] png4x4 = createSyntheticImage("png", 4, 4);
        ImageBudgetLimits limits = new ImageBudgetLimits(8, 8, 64);
        AtomicInteger attempt = new AtomicInteger();
        String secretError = "secret-decode-error-/private/path";

        GuardedImageDecoder<BufferedImage> decoder = new GuardedImageDecoder<>(
                ImageBudgetProofTest::probeBoundsWithImageIO,
                (bytes, dims) -> {
                    int call = attempt.incrementAndGet();
                    if (call == 1) {
                        return null;
                    }
                    if (call == 2) {
                        throw new IOException(secretError);
                    }
                    return decodeWithImageIO(bytes, dims);
                });

        GuardedImageDecodeResult<BufferedImage> nullDecode = decoder.decode(png4x4, limits);
        assertEquals(GuardedImageDecodeResult.Status.DECODE_FAILED, nullDecode.status(), "null decode fails");
        assertTrue(nullDecode.fullDecodeAttempted(), "fullDecodeAttempted true");
        assertNull(nullDecode.image(), "image null");

        GuardedImageDecodeResult<BufferedImage> throwingDecode = decoder.decode(png4x4, limits);
        assertEquals(GuardedImageDecodeResult.Status.DECODE_FAILED, throwingDecode.status(), "throwing decode fails");
        assertTrue(throwingDecode.fullDecodeAttempted(), "fullDecodeAttempted true");
        assertNull(throwingDecode.image(), "image null");
        assertFalse(throwingDecode.toString().contains(secretError),
                "diagnostics must not leak decode exception text");

        GuardedImageDecodeResult<BufferedImage> recovered = decoder.decode(png4x4, limits);
        assertTrue(recovered.isDecoded(), "subsequent valid image decodes after prior failures");
        assertEquals(4, recovered.image().getWidth(), "recovered width");
        assertEquals(4, recovered.image().getHeight(), "recovered height");
    }

    /**
     * Host-JVM bounds-only prober backed by standard JDK {@link ImageIO} {@link ImageReader}
     * metadata calls ({@code getWidth(0)} / {@code getHeight(0)}) without calling {@code read(0)}.
     */
    private static ImageMetadataProbeResult probeBoundsWithImageIO(EncodedImageBytes imageBytes)
            throws IOException {
        try (InputStream raw = imageBytes.openStream();
             ImageInputStream imageStream = ImageIO.createImageInputStream(raw)) {
            if (imageStream == null) {
                return ImageMetadataProbeResult.unknown();
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(imageStream);
            if (!readers.hasNext()) {
                return ImageMetadataProbeResult.unknown();
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(imageStream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                return ImageMetadataProbeResult.fromRawBounds(width, height);
            } finally {
                reader.dispose();
            }
        }
    }

    private static BufferedImage decodeWithImageIO(
            EncodedImageBytes imageBytes,
            ImageDimensions expectedDimensions) throws IOException {
        try (InputStream raw = imageBytes.openStream()) {
            BufferedImage image = ImageIO.read(raw);
            if (image == null) {
                return null;
            }
            if (image.getWidth() != expectedDimensions.width()
                    || image.getHeight() != expectedDimensions.height()) {
                return null;
            }
            return image;
        }
    }

    private static byte[] createSyntheticImage(String format, int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                image.setRGB(x, y, 0x336699);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean written = ImageIO.write(image, format, out);
        if (!written) {
            throw new IllegalStateException("JDK ImageIO writer unavailable for format " + format);
        }
        return out.toByteArray();
    }

    @FunctionalInterface
    private interface TestCase {
        void run() throws Exception;
    }

    private static void run(String name, TestCase testCase) {
        try {
            testCase.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable error) {
            failed++;
            System.err.println("FAIL " + name + ": " + error);
            error.printStackTrace(System.err);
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

    private static void expectArithmeticException(Runnable action) {
        try {
            action.run();
        } catch (ArithmeticException expected) {
            return;
        }
        throw new AssertionError("expected ArithmeticException");
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("assertTrue failed: " + message);
        }
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError("assertFalse failed: " + message);
        }
    }

    private static void assertNull(Object value, String message) {
        if (value != null) {
            throw new AssertionError("assertNull failed (" + message + "): got " + value);
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(
                    "assertEquals failed (" + message + "): expected=" + expected + ", actual=" + actual);
        }
    }
}
