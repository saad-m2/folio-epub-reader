package org.leafreader.spike.imagebudget;

import java.util.Objects;

/**
 * Pure, host-independent evaluator for pre-decode image dimension and decoded-pixel budgets.
 *
 * <p>Enforces exact positive dimensions, inclusive per-axis width/height limits, inclusive total
 * decoded-pixel limits with overflow-safe 64-bit math, and fail-closed rejection on unknown or
 * failed metadata.</p>
 */
public final class ImageBudgetEvaluator {
    public ImageBudgetDecision evaluate(
            ImageMetadataProbeResult probeResult,
            ImageBudgetLimits limits) {
        Objects.requireNonNull(limits, "limits");
        if (probeResult == null) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.UNKNOWN_METADATA,
                    null,
                    -1L);
        }
        if (probeResult.status() == ImageMetadataProbeResult.Status.FAILED) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.METADATA_PROBE_FAILED,
                    null,
                    -1L);
        }
        ImageDimensions dimensions = probeResult.dimensions();
        if (probeResult.status() != ImageMetadataProbeResult.Status.KNOWN || dimensions == null) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.UNKNOWN_METADATA,
                    null,
                    -1L);
        }
        return evaluateDimensions(dimensions.width(), dimensions.height(), limits);
    }

    /**
     * Evaluates raw width and height values against {@code limits}.
     *
     * <p>Accepts {@code long} inputs so callers and tests can exercise both 32-bit {@code int}
     * overflow boundaries (e.g., {@code 50_000 x 50_000}) and 64-bit {@code long} overflow
     * fail-closed handling.</p>
     */
    public ImageBudgetDecision evaluateDimensions(
            long width,
            long height,
            ImageBudgetLimits limits) {
        Objects.requireNonNull(limits, "limits");
        if (width <= 0L || height <= 0L) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.NON_POSITIVE_DIMENSIONS,
                    null,
                    -1L);
        }

        final long pixelCount;
        try {
            pixelCount = ImageDimensions.checkedPixelCount(width, height);
        } catch (ArithmeticException overflow) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.PIXEL_COUNT_OVERFLOW,
                    null,
                    -1L);
        }

        ImageDimensions representable = (width <= Integer.MAX_VALUE && height <= Integer.MAX_VALUE)
                ? new ImageDimensions((int) width, (int) height)
                : null;

        if (width > limits.maxWidth()) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.WIDTH_EXCEEDED,
                    representable,
                    pixelCount);
        }
        if (height > limits.maxHeight()) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.HEIGHT_EXCEEDED,
                    representable,
                    pixelCount);
        }
        if (pixelCount > limits.maxPixels()) {
            return ImageBudgetDecision.rejected(
                    ImageBudgetDecision.Reason.TOTAL_PIXELS_EXCEEDED,
                    representable,
                    pixelCount);
        }

        return ImageBudgetDecision.admitted(representable);
    }
}
