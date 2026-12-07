package org.leafreader.spike.sourceaccess.identity;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;

/**
 * Dependency-free bounded streaming SHA-256 fingerprinter for non-seekable, unknown-length streams.
 *
 * <p>Properties enforced:
 * <ul>
 *   <li>Uses a single fixed-size scratch buffer and never buffers the stream or writes to disk.</li>
 *   <li>Never calls {@link InputStream#available()}, {@link InputStream#mark(int)},
 *       {@link InputStream#reset()}, or {@link InputStream#skip(long)}, and never trusts any
 *       caller- or provider-reported size metadata.</li>
 *   <li>Enforces an inclusive byte cap {@code maxBytes} with a one-byte probe at exact capacity so
 *       clean EOF at {@code maxBytes} succeeds while {@code maxBytes + 1} fails closed without
 *       draining the rest of the stream. Probe count reporting saturates at {@link Long#MAX_VALUE}
 *       so an overrun at {@code maxBytes == Long.MAX_VALUE} never overflows.</li>
 *   <li>Supports cooperative cancellation before, during, and after reading, always closes the
 *       supplied stream before returning, and fails closed if {@code close()} throws on an
 *       otherwise successful pass.</li>
 *   <li>Produces fixed safe error messages without raw URIs, paths, content, or exception text.</li>
 * </ul>
 *
 * <p>A successful {@link ContentFingerprint} attests only to the single stream pass consumed by
 * {@link #fingerprint(InputStream, CancellationSignal)}. It does not validate EPUB structure and
 * must not be equated with an independently reopened stream from the same URI.
 */
public final class BoundedSha256Fingerprinter {

    public static final int DEFAULT_BUFFER_SIZE = 4096;
    public static final int MAX_BUFFER_SIZE = 65536;
    private static final int MAX_CONSECUTIVE_ZERO_READS = 8;
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private final long maxBytes;
    private final int bufferSize;

    public BoundedSha256Fingerprinter(long maxBytes) {
        this(maxBytes, DEFAULT_BUFFER_SIZE);
    }

    public BoundedSha256Fingerprinter(long maxBytes, int bufferSize) {
        if (maxBytes <= 0L) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        if (bufferSize <= 0 || bufferSize > MAX_BUFFER_SIZE) {
            throw new IllegalArgumentException(
                    "bufferSize must be between 1 and " + MAX_BUFFER_SIZE);
        }
        this.maxBytes = maxBytes;
        this.bufferSize = bufferSize;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public int bufferSize() {
        return bufferSize;
    }

    public FingerprintResult fingerprint(InputStream stream) {
        return fingerprint(stream, CancellationSignal.NEVER);
    }

    public FingerprintResult fingerprint(InputStream stream, CancellationSignal cancellation) {
        Objects.requireNonNull(stream, "stream");
        Objects.requireNonNull(cancellation, "cancellation");

        byte[] scratch = new byte[bufferSize];
        MessageDigest digest = newSha256Digest();
        long bytesRead = 0L;
        int consecutiveZeroReads = 0;
        FingerprintResult outcome = null;

        try {
            if (cancellation.isCancelled()) {
                outcome = FingerprintResult.cancelled(0L);
            } else {
                while (true) {
                    if (cancellation.isCancelled()) {
                        outcome = FingerprintResult.cancelled(bytesRead);
                        break;
                    }

                    long remaining = maxBytes - bytesRead;
                    if (remaining == 0L) {
                        // Probe one byte to distinguish clean EOF at the inclusive cap from overrun.
                        int probe = stream.read(scratch, 0, 1);
                        if (probe == -1) {
                            break;
                        }
                        if (probe == 0) {
                            consecutiveZeroReads++;
                            if (consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                                outcome = FingerprintResult.readError(bytesRead);
                                break;
                            }
                            continue;
                        }
                        if (probe != 1) {
                            outcome = FingerprintResult.readError(bytesRead);
                            break;
                        }
                        bytesRead = saturatingIncrement(bytesRead);
                        outcome = FingerprintResult.limitExceeded(bytesRead);
                        break;
                    }

                    int request = (int) Math.min(scratch.length, remaining);
                    int read = stream.read(scratch, 0, request);
                    if (read == -1) {
                        break;
                    }
                    if (read == 0) {
                        consecutiveZeroReads++;
                        if (consecutiveZeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                            outcome = FingerprintResult.readError(bytesRead);
                            break;
                        }
                        continue;
                    }
                    if (read < -1 || read > request) {
                        outcome = FingerprintResult.readError(bytesRead);
                        break;
                    }

                    consecutiveZeroReads = 0;
                    digest.update(scratch, 0, read);
                    bytesRead += read;
                }

                if (outcome == null) {
                    if (cancellation.isCancelled()) {
                        outcome = FingerprintResult.cancelled(bytesRead);
                    } else if (bytesRead == 0L) {
                        outcome = FingerprintResult.emptyStream();
                    } else {
                        String hex = toLowerHex(digest.digest());
                        outcome = FingerprintResult.ok(new ContentFingerprint(hex, bytesRead));
                    }
                }
            }
        } catch (IOException readFailure) {
            outcome = FingerprintResult.readError(bytesRead);
        } finally {
            Arrays.fill(scratch, (byte) 0);
            try {
                stream.close();
            } catch (IOException closeFailure) {
                if (outcome == null || outcome.isOk()) {
                    outcome = FingerprintResult.closeError(bytesRead);
                }
            }
        }

        return outcome;
    }

    /** Overflow-safe increment used for one-byte overrun probe reporting at {@link Long#MAX_VALUE}. */
    static long saturatingIncrement(long value) {
        return value == Long.MAX_VALUE ? Long.MAX_VALUE : value + 1L;
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 MessageDigest is unavailable", e);
        }
    }

    private static String toLowerHex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 0xFF;
            chars[i * 2] = HEX_DIGITS[value >>> 4];
            chars[i * 2 + 1] = HEX_DIGITS[value & 0x0F];
        }
        return new String(chars);
    }
}
