package org.leafreader.spike.imagebudget;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Immutable defensive snapshot of encoded image bytes.
 *
 * <p>Binding both pre-decode bounds probing and subsequent full decode to the same
 * {@code EncodedImageBytes} instance prevents caller-array mutation or reopen-TOCTOU mismatches
 * between header inspection and full pixel decode.</p>
 */
public final class EncodedImageBytes {
    private static final EncodedImageBytes EMPTY = new EncodedImageBytes(new byte[0]);

    private final byte[] bytes;

    private EncodedImageBytes(byte[] ownedCopy) {
        this.bytes = ownedCopy;
    }

    /** Creates an immutable snapshot by defensively copying {@code rawBytes}. */
    public static EncodedImageBytes copyOf(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return EMPTY;
        }
        return new EncodedImageBytes(Arrays.copyOf(rawBytes, rawBytes.length));
    }

    public int length() {
        return bytes.length;
    }

    public boolean isEmpty() {
        return bytes.length == 0;
    }

    /** Returns a fresh read-only stream positioned at byte 0 of this immutable snapshot. */
    public InputStream openStream() {
        return new ByteArrayInputStream(bytes);
    }

    /** Returns a fresh read-only {@link ByteBuffer} view over this immutable snapshot. */
    public ByteBuffer asReadOnlyBuffer() {
        return ByteBuffer.wrap(bytes).asReadOnlyBuffer();
    }

    /** Returns a fresh defensive copy for APIs that require a {@code byte[]} parameter. */
    public byte[] toByteArray() {
        return Arrays.copyOf(bytes, bytes.length);
    }
}
