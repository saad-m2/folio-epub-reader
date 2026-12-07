package org.leafreader.spike.imagebudget;

/**
 * Immutable pre-decode admission or fail-closed rejection decision.
 *
 * <p>Diagnostics contain only enum values and numeric counters; never file paths, URIs, archive
 * entry names, or raw exception messages.</p>
 */
public final class ImageBudgetDecision {
    public enum Status {
        ADMITTED,
        REJECTED
    }

    public enum Reason {
        NONE,
        EMPTY_INPUT,
        UNKNOWN_METADATA,
        METADATA_PROBE_FAILED,
        NON_POSITIVE_DIMENSIONS,
        WIDTH_EXCEEDED,
        HEIGHT_EXCEEDED,
        PIXEL_COUNT_OVERFLOW,
        TOTAL_PIXELS_EXCEEDED
    }

    private final Status status;
    private final Reason reason;
    private final ImageDimensions dimensions;
    private final long pixelCount;

    private ImageBudgetDecision(
            Status status,
            Reason reason,
            ImageDimensions dimensions,
            long pixelCount) {
        this.status = status;
        this.reason = reason;
        this.dimensions = dimensions;
        this.pixelCount = pixelCount;
    }

    static ImageBudgetDecision admitted(ImageDimensions dimensions) {
        return new ImageBudgetDecision(
                Status.ADMITTED,
                Reason.NONE,
                dimensions,
                dimensions.pixelCount());
    }

    static ImageBudgetDecision rejected(
            Reason reason,
            ImageDimensions dimensions,
            long pixelCount) {
        return new ImageBudgetDecision(Status.REJECTED, reason, dimensions, pixelCount);
    }

    public Status status() {
        return status;
    }

    public Reason reason() {
        return reason;
    }

    public boolean isAdmitted() {
        return status == Status.ADMITTED;
    }

    /** Positive dimensions when known and representable as {@code int}; {@code null} otherwise. */
    public ImageDimensions dimensions() {
        return dimensions;
    }

    /** Exact positive pixel count when computed without overflow; {@code -1L} otherwise. */
    public long pixelCount() {
        return pixelCount;
    }

    @Override
    public String toString() {
        return "ImageBudgetDecision{status=" + status
                + ", reason=" + reason
                + ", dimensions=" + dimensions
                + ", pixelCount=" + pixelCount + '}';
    }
}
