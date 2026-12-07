package org.leafreader.spike.imagebudget;

/**
 * Exact positive image dimensions with overflow-safe decoded pixel count.
 */
public final class ImageDimensions {
    private final int width;
    private final int height;
    private final long pixelCount;

    public ImageDimensions(int width, int height) {
        if (width <= 0) {
            throw new IllegalArgumentException("width must be positive");
        }
        if (height <= 0) {
            throw new IllegalArgumentException("height must be positive");
        }
        this.width = width;
        this.height = height;
        this.pixelCount = checkedPixelCount(width, height);
    }

    /**
     * Computes {@code width * height} in 64-bit signed arithmetic after verifying both dimensions
     * are strictly positive.
     *
     * @throws IllegalArgumentException if either dimension is zero or negative
     * @throws ArithmeticException if the 64-bit product overflows {@code long}
     */
    public static long checkedPixelCount(long width, long height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("dimensions must be positive");
        }
        return Math.multiplyExact(width, height);
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    /** Exact positive {@code (long) width * (long) height} without 32-bit integer overflow. */
    public long pixelCount() {
        return pixelCount;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ImageDimensions)) {
            return false;
        }
        ImageDimensions that = (ImageDimensions) other;
        return this.width == that.width && this.height == that.height;
    }

    @Override
    public int hashCode() {
        return 31 * width + height;
    }

    @Override
    public String toString() {
        return width + "x" + height;
    }
}
