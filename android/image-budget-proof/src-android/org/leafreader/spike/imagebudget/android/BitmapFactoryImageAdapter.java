package org.leafreader.spike.imagebudget.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import org.leafreader.spike.imagebudget.EncodedImageBytes;
import org.leafreader.spike.imagebudget.GuardedImageDecoder;
import org.leafreader.spike.imagebudget.ImageBoundsProber;
import org.leafreader.spike.imagebudget.ImageDimensions;
import org.leafreader.spike.imagebudget.ImageFullDecoder;
import org.leafreader.spike.imagebudget.ImageMetadataProbeResult;

/**
 * Narrow Android SDK adapter backed by standard {@link BitmapFactory}.
 *
 * <p>Preflight uses {@code BitmapFactory.Options.inJustDecodeBounds = true} on the immutable
 * {@link EncodedImageBytes} snapshot so header bounds are checked without allocating decoded pixel
 * storage. Full decode runs only after {@link GuardedImageDecoder} admits those dimensions and
 * operates on the exact same byte snapshot.</p>
 *
 * <p>Scope note: compiling this adapter against {@code android.jar} verifies SDK API compatibility
 * only; it is not an Android runtime proof. EXIF orientation, animated/vector formats, density or
 * downsampling policy, and actual Android heap/native memory behavior remain outside this narrow
 * proof.</p>
 */
public final class BitmapFactoryImageAdapter
        implements ImageBoundsProber, ImageFullDecoder<Bitmap> {

    /** Creates a {@link GuardedImageDecoder} wired to this {@link BitmapFactory} adapter. */
    public GuardedImageDecoder<Bitmap> createGuardedDecoder() {
        return new GuardedImageDecoder<>(this, this);
    }

    @Override
    public ImageMetadataProbeResult probeBounds(EncodedImageBytes imageBytes) {
        if (imageBytes == null || imageBytes.isEmpty()) {
            return ImageMetadataProbeResult.unknown();
        }
        byte[] bytes = imageBytes.toByteArray();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        return ImageMetadataProbeResult.fromRawBounds(options.outWidth, options.outHeight);
    }

    @Override
    public Bitmap decode(EncodedImageBytes imageBytes, ImageDimensions expectedDimensions) {
        if (imageBytes == null || imageBytes.isEmpty() || expectedDimensions == null) {
            return null;
        }
        byte[] bytes = imageBytes.toByteArray();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = false;
        options.inScaled = false;
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (bitmap == null) {
            return null;
        }
        if (bitmap.getWidth() != expectedDimensions.width()
                || bitmap.getHeight() != expectedDimensions.height()) {
            bitmap.recycle();
            return null;
        }
        return bitmap;
    }
}
