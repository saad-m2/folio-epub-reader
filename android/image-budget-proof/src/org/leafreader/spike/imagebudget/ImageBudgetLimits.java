package org.leafreader.spike.imagebudget;

/**
 * Inclusive pre-decode dimension and decoded-pixel maximums for one image.
 *
 * <p>All values used in this feasibility proof are deliberately small toy/test limits, not
 * production caps. Production budgets require Android runtime profiling under {@code A03}/{@code A05}.
 * Furthermore, a decoded pixel cap is <em>not</em> equivalent to a memory cap: actual byte and heap
 * usage depends on pixel format (bytes per pixel), codec scratch buffers, color-space conversion,
 * multi-frame animation, orientation/density/downsampling policy, and engine raster caches.</p>
 */
public final class ImageBudgetLimits {
    private final int maxWidth;
    private final int maxHeight;
    private final long maxPixels;

    public ImageBudgetLimits(int maxWidth, int maxHeight, long maxPixels) {
        if (maxWidth <= 0) {
            throw new IllegalArgumentException("maxWidth must be positive");
        }
        if (maxHeight <= 0) {
            throw new IllegalArgumentException("maxHeight must be positive");
        }
        if (maxPixels <= 0) {
            throw new IllegalArgumentException("maxPixels must be positive");
        }
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.maxPixels = maxPixels;
    }

    /** Inclusive maximum image width in pixels (must be positive). */
    public int maxWidth() {
        return maxWidth;
    }

    /** Inclusive maximum image height in pixels (must be positive). */
    public int maxHeight() {
        return maxHeight;
    }

    /** Inclusive maximum total decoded pixel count ({@code width * height}, must be positive). */
    public long maxPixels() {
        return maxPixels;
    }

    @Override
    public String toString() {
        return "ImageBudgetLimits{maxWidth=" + maxWidth
                + ", maxHeight=" + maxHeight
                + ", maxPixels=" + maxPixels + '}';
    }
}
