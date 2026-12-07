package org.leafreader.spike.imagebudget;

import java.util.Objects;

/**
 * Outcome of a header/bounds-only metadata probe before any full image decode.
 *
 * <p>Only strictly positive width and height produce {@link Status#KNOWN}. Non-positive bounds
 * (such as {@code -1} or {@code 0} from {@code BitmapFactory.Options}) map fail-closed to
 * {@link Status#UNKNOWN}.</p>
 */
public final class ImageMetadataProbeResult {
    public enum Status {
        KNOWN,
        UNKNOWN,
        FAILED
    }

    private static final ImageMetadataProbeResult UNKNOWN_INSTANCE =
            new ImageMetadataProbeResult(Status.UNKNOWN, null);
    private static final ImageMetadataProbeResult FAILED_INSTANCE =
            new ImageMetadataProbeResult(Status.FAILED, null);

    private final Status status;
    private final ImageDimensions dimensions;

    private ImageMetadataProbeResult(Status status, ImageDimensions dimensions) {
        this.status = status;
        this.dimensions = dimensions;
    }

    /** Builds a known result from validated positive dimensions. */
    public static ImageMetadataProbeResult known(ImageDimensions dimensions) {
        return new ImageMetadataProbeResult(
                Status.KNOWN,
                Objects.requireNonNull(dimensions, "dimensions"));
    }

    /**
     * Converts raw header bounds (for example {@code outWidth}/{@code outHeight}) into a probe
     * result, failing closed to {@link Status#UNKNOWN} whenever either dimension is zero or
     * negative.
     */
    public static ImageMetadataProbeResult fromRawBounds(int width, int height) {
        if (width <= 0 || height <= 0) {
            return UNKNOWN_INSTANCE;
        }
        return new ImageMetadataProbeResult(Status.KNOWN, new ImageDimensions(width, height));
    }

    /** Metadata could not be determined (unsupported format, missing/unknown bounds, etc.). */
    public static ImageMetadataProbeResult unknown() {
        return UNKNOWN_INSTANCE;
    }

    /** Metadata probing failed with an I/O or decoder error. */
    public static ImageMetadataProbeResult failed() {
        return FAILED_INSTANCE;
    }

    public Status status() {
        return status;
    }

    /** Positive dimensions when {@link #status()} is {@link Status#KNOWN}; {@code null} otherwise. */
    public ImageDimensions dimensions() {
        return dimensions;
    }

    @Override
    public String toString() {
        return "ImageMetadataProbeResult{status=" + status
                + ", dimensions=" + dimensions + '}';
    }
}
