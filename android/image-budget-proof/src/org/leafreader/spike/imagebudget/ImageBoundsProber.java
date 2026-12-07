package org.leafreader.spike.imagebudget;

/**
 * Narrow header/bounds-only metadata prober contract.
 *
 * <p>Implementations must inspect only image bounds/metadata from the supplied immutable bytes
 * without performing a full pixel decode.</p>
 */
@FunctionalInterface
public interface ImageBoundsProber {
    ImageMetadataProbeResult probeBounds(EncodedImageBytes imageBytes) throws Exception;
}
