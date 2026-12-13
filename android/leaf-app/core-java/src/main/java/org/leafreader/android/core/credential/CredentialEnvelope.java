package org.leafreader.android.core.credential;

import java.util.Arrays;
import java.util.Objects;

/**
 * Bounded, versioned AES-256-GCM ciphertext envelope.
 */
public final class CredentialEnvelope {
    public static final int FORMAT_VERSION = 1;
    public static final int IV_LENGTH_BYTES = 12;
    public static final int AUTH_TAG_LENGTH_BITS = 128;
    public static final int AUTH_TAG_LENGTH_BYTES = AUTH_TAG_LENGTH_BITS / 8;
    public static final int MAX_PLAINTEXT_BYTES = 2048;
    public static final int MAX_CIPHERTEXT_BYTES = MAX_PLAINTEXT_BYTES + AUTH_TAG_LENGTH_BYTES;
    public static final int HEADER_LENGTH_BYTES = 6;
    public static final int MIN_ENVELOPE_BYTES =
            HEADER_LENGTH_BYTES + IV_LENGTH_BYTES + AUTH_TAG_LENGTH_BYTES + 1;
    public static final int MAX_ENVELOPE_BYTES =
            HEADER_LENGTH_BYTES + IV_LENGTH_BYTES + MAX_CIPHERTEXT_BYTES;

    private final byte[] iv;
    private final byte[] ciphertext;

    public CredentialEnvelope(byte[] iv, byte[] ciphertext) {
        Objects.requireNonNull(iv, "iv");
        Objects.requireNonNull(ciphertext, "ciphertext");
        if (iv.length != IV_LENGTH_BYTES) {
            throw new IllegalArgumentException("iv");
        }
        if (ciphertext.length < AUTH_TAG_LENGTH_BYTES + 1 || ciphertext.length > MAX_CIPHERTEXT_BYTES) {
            throw new IllegalArgumentException("ciphertext");
        }
        this.iv = iv.clone();
        this.ciphertext = ciphertext.clone();
    }

    public int version() {
        return FORMAT_VERSION;
    }

    public byte[] iv() {
        return iv.clone();
    }

    public byte[] ciphertext() {
        return ciphertext.clone();
    }

    public byte[] encode() {
        int total = HEADER_LENGTH_BYTES + IV_LENGTH_BYTES + ciphertext.length;
        byte[] encoded = new byte[total];
        encoded[0] = (byte) FORMAT_VERSION;
        encoded[1] = (byte) IV_LENGTH_BYTES;
        writeInt32(encoded, 2, ciphertext.length);
        System.arraycopy(iv, 0, encoded, HEADER_LENGTH_BYTES, IV_LENGTH_BYTES);
        System.arraycopy(ciphertext, 0, encoded, HEADER_LENGTH_BYTES + IV_LENGTH_BYTES,
                ciphertext.length);
        return encoded;
    }

    public static ParseResult parse(byte[] encoded) {
        Objects.requireNonNull(encoded, "encoded");
        if (encoded.length == 0) {
            return ParseResult.failure(CredentialFailureCode.MALFORMED_ENVELOPE);
        }
        int version = encoded[0] & 0xFF;
        if (version != FORMAT_VERSION) {
            return ParseResult.failure(CredentialFailureCode.UNSUPPORTED_ENVELOPE_VERSION);
        }
        if (encoded.length > MAX_ENVELOPE_BYTES) {
            return ParseResult.failure(CredentialFailureCode.ENVELOPE_TOO_LARGE);
        }
        if (encoded.length < MIN_ENVELOPE_BYTES) {
            return ParseResult.failure(CredentialFailureCode.MALFORMED_ENVELOPE);
        }
        int ivLength = encoded[1] & 0xFF;
        if (ivLength != IV_LENGTH_BYTES) {
            return ParseResult.failure(CredentialFailureCode.MALFORMED_ENVELOPE);
        }
        long ciphertextLength = Integer.toUnsignedLong(readInt32(encoded, 2));
        if (ciphertextLength < AUTH_TAG_LENGTH_BYTES + 1L) {
            return ParseResult.failure(CredentialFailureCode.MALFORMED_ENVELOPE);
        }
        if (ciphertextLength > MAX_CIPHERTEXT_BYTES) {
            return ParseResult.failure(CredentialFailureCode.ENVELOPE_TOO_LARGE);
        }
        long expectedLength = (long) HEADER_LENGTH_BYTES + ivLength + ciphertextLength;
        if (expectedLength != encoded.length) {
            return ParseResult.failure(CredentialFailureCode.MALFORMED_ENVELOPE);
        }
        byte[] iv = Arrays.copyOfRange(encoded, HEADER_LENGTH_BYTES,
                HEADER_LENGTH_BYTES + ivLength);
        byte[] ciphertext = Arrays.copyOfRange(encoded, HEADER_LENGTH_BYTES + ivLength,
                encoded.length);
        return ParseResult.success(new CredentialEnvelope(iv, ciphertext));
    }

    private static int readInt32(byte[] source, int offset) {
        return ((source[offset] & 0xFF) << 24)
                | ((source[offset + 1] & 0xFF) << 16)
                | ((source[offset + 2] & 0xFF) << 8)
                | (source[offset + 3] & 0xFF);
    }

    private static void writeInt32(byte[] target, int offset, int value) {
        target[offset] = (byte) (value >>> 24);
        target[offset + 1] = (byte) (value >>> 16);
        target[offset + 2] = (byte) (value >>> 8);
        target[offset + 3] = (byte) value;
    }

    public static final class ParseResult {
        private final CredentialEnvelope envelope;
        private final CredentialFailureCode failure;

        private ParseResult(CredentialEnvelope envelope, CredentialFailureCode failure) {
            this.envelope = envelope;
            this.failure = failure;
        }

        static ParseResult success(CredentialEnvelope envelope) {
            return new ParseResult(envelope, null);
        }

        static ParseResult failure(CredentialFailureCode failure) {
            return new ParseResult(null, Objects.requireNonNull(failure, "failure"));
        }

        public boolean isSuccess() {
            return envelope != null;
        }

        public CredentialEnvelope envelope() {
            if (envelope == null) {
                throw new IllegalStateException("parse failed");
            }
            return envelope;
        }

        public CredentialFailureCode failure() {
            return failure;
        }

        @Override
        public String toString() {
            return isSuccess() ? "CredentialEnvelope.ParseResult{success}"
                    : "CredentialEnvelope.ParseResult{" + failure.name() + "}";
        }
    }
}
