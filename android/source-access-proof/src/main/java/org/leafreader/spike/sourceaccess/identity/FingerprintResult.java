package org.leafreader.spike.sourceaccess.identity;

import java.util.Objects;

/**
 * Immutable result of a single bounded streaming SHA-256 pass.
 *
 * <p>Diagnostic messages are fixed safe strings and never include raw URIs, file paths, stream
 * content, or underlying exception text. {@link #toString()} formats only status, presence flag,
 * and numeric byte count, omitting digest values and message text.
 */
public record FingerprintResult(
        Status status,
        ContentFingerprint fingerprint,
        long bytesRead,
        String safeMessage) {

    /**
     * Outcome status of a single bounded streaming SHA-256 fingerprint pass.
     */
    public enum Status {
        /** Stream reached clean EOF within the inclusive byte cap and produced a fingerprint. */
        OK,
        /** Stream reached EOF at zero bytes; no fingerprint was produced. */
        EMPTY_STREAM,
        /** Stream exceeded the inclusive byte cap; reading stopped early and no fingerprint was produced. */
        LIMIT_EXCEEDED,
        /** Cooperative cancellation interrupted the pass; no fingerprint was produced. */
        CANCELLED,
        /** Stream reading failed or violated InputStream read semantics; no fingerprint was produced. */
        READ_ERROR,
        /** Stream reading finished, but closing the stream failed; fails closed with no fingerprint. */
        CLOSE_ERROR
    }

    public FingerprintResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(safeMessage, "safeMessage");
        if (bytesRead < 0L) {
            throw new IllegalArgumentException("bytesRead must be non-negative");
        }
        if (safeMessage.isEmpty()) {
            throw new IllegalArgumentException("safeMessage must not be empty");
        }
        if (status == Status.OK) {
            if (fingerprint == null) {
                throw new IllegalArgumentException("OK result must include a fingerprint");
            }
            if (bytesRead != fingerprint.byteLength()) {
                throw new IllegalArgumentException("bytesRead must match fingerprint byteLength");
            }
        } else if (fingerprint != null) {
            throw new IllegalArgumentException("non-OK result must not include a fingerprint");
        }
    }

    public boolean isOk() {
        return status == Status.OK;
    }

    public static FingerprintResult ok(ContentFingerprint fingerprint) {
        Objects.requireNonNull(fingerprint, "fingerprint");
        return new FingerprintResult(
                Status.OK,
                fingerprint,
                fingerprint.byteLength(),
                "Bounded stream fingerprinted.");
    }

    public static FingerprintResult emptyStream() {
        return new FingerprintResult(
                Status.EMPTY_STREAM,
                null,
                0L,
                "Stream is empty.");
    }

    public static FingerprintResult limitExceeded(long bytesRead) {
        return new FingerprintResult(
                Status.LIMIT_EXCEEDED,
                null,
                bytesRead,
                "Stream exceeded the configured byte limit.");
    }

    public static FingerprintResult cancelled(long bytesRead) {
        return new FingerprintResult(
                Status.CANCELLED,
                null,
                bytesRead,
                "Fingerprinting was cancelled.");
    }

    public static FingerprintResult readError(long bytesRead) {
        return new FingerprintResult(
                Status.READ_ERROR,
                null,
                bytesRead,
                "Stream read failed.");
    }

    public static FingerprintResult closeError(long bytesRead) {
        return new FingerprintResult(
                Status.CLOSE_ERROR,
                null,
                bytesRead,
                "Stream cleanup failed.");
    }

    @Override
    public String toString() {
        return "FingerprintResult[status=" + status
                + ", hasFingerprint=" + (fingerprint != null)
                + ", bytesRead=" + bytesRead + "]";
    }
}
