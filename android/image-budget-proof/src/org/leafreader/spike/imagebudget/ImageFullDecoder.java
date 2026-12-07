package org.leafreader.spike.imagebudget;

/**
 * Narrow full-image decoder contract invoked only after preflight budget admission.
 *
 * @param <T> decoded image representation (for example {@code android.graphics.Bitmap} on Android
 *     or {@code java.awt.image.BufferedImage} in host JVM tests)
 */
@FunctionalInterface
public interface ImageFullDecoder<T> {
    T decode(EncodedImageBytes imageBytes, ImageDimensions expectedDimensions) throws Exception;
}
