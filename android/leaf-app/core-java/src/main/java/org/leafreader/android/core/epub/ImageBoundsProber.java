package org.leafreader.android.core.epub;

/**
 * Probes image dimensions from encoded bytes without fully decoding pixel buffers when possible.
 */
public interface ImageBoundsProber {

    ImageDimensions probe(byte[] bytes, String mimeType);

    final class ImageDimensions {
        private final int width;
        private final int height;

        public ImageDimensions(int width, int height) {
            this.width = width;
            this.height = height;
        }

        public int width() {
            return width;
        }

        public int height() {
            return height;
        }
    }
}
