package org.leafreader.credential.crypto;

import java.util.Arrays;
import java.util.Objects;

/**
 * Bounded, versioned AES-256-GCM ciphertext envelope.
 *
 * <p>Version 1 layout:</p>
 *
 * <pre>
 * offset size field
 * 0      1    format version (1)
 * 1      1    nonce length (12)
 * 2      4    ciphertext+tag length, big-endian unsigned int32
 * 6      12   provider-generated nonce
 * 18     N    ciphertext followed by the 16-byte GCM tag
 * </pre>
 *
 * <p>The nonce is never caller-supplied on the seal path; see {@link CredentialCipher}. Parsing is
 * strict: unknown versions fail before any key lookup, declared lengths must match the actual byte
 * count with no trailing bytes, and the nonce length is fixed.</p>
 */
public final class CredentialEnvelope {
    /** Envelope format version implemented by this proof. */
    public static final int FORMAT_VERSION = 1;

    /** Required GCM nonce length in bytes. */
    public static final int IV_LENGTH_BYTES = 12;

    /** Required GCM authentication tag length in bits. */
    public static final int AUTH_TAG_LENGTH_BITS = 128;

    /** GCM authentication tag length in bytes. */
    public static final int AUTH_TAG_LENGTH_BYTES = AUTH_TAG_LENGTH_BITS / 8;

    /** Proof cap on credential plaintext bytes; credentials are small. */
    public static final int MAX_PLAINTEXT_BYTES = 2048;

    /** Maximum ciphertext+tag length accepted inside an envelope. */
    public static final int MAX_CIPHERTEXT_BYTES = MAX_PLAINTEXT_BYTES + AUTH_TAG_LENGTH_BYTES;

    /** Fixed header length in bytes. */
    public static final int HEADER_LENGTH_BYTES = 6;

    /** Smallest valid envelope: header + nonce + tag + one plaintext byte. */
    public static final int MIN_ENVELOPE_BYTES =
            HEADER_LENGTH_BYTES + IV_LENGTH_BYTES + AUTH_TAG_LENGTH_BYTES + 1;

    /** Largest valid envelope for this version. */
    public static final int MAX_ENVELOPE_BYTES =
            HEADER_LENGTH_BYTES + IV_LENGTH_BYTES + MAX_CIPHERTEXT_BYTES;

    private final byte[] iv;
    private final byte[] ciphertext;

    /**
     * Creates a validated envelope from a nonce and ciphertext+tag.
     *
     * @throws IllegalArgumentException on a wrong nonce length, empty/oversized ciphertext, or
     *     ciphertext shorter than an authentication tag plus one plaintext byte
     */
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

    /** Returns the format version written by {@link #encode()}. */
    public int version() {
        return FORMAT_VERSION;
    }

    /** Returns a defensive copy of the nonce. */
    public byte[] iv() {
        return iv.clone();
    }

    /** Returns a defensive copy of the ciphertext including the authentication tag. */
    public byte[] ciphertext() {
        return ciphertext.clone();
    }

    /** Returns the encoded envelope bytes. */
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

    /**
     * Parses an envelope without contacting any key source.
     *
     * @throws NullPointerException when {@code encoded} is {@code null}
     */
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

    /** Outcome of parsing an envelope: exactly one of an envelope or a failure code. */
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

        /** Returns whether parsing produced an envelope. */
        public boolean isSuccess() {
            return envelope != null;
        }

        /** Returns the parsed envelope, or fails when parsing rejected the input. */
        public CredentialEnvelope envelope() {
            if (envelope == null) {
                throw new IllegalStateException("parse failed");
            }
            return envelope;
        }

        /** Returns the failure code, or {@code null} when parsing succeeded. */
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
