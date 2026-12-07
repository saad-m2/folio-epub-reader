package org.leafreader.spike.sourceaccess.identity;

import java.util.Objects;

/**
 * Immutable SHA-256 content fingerprint of a single completed bounded stream pass.
 *
 * <p>This value attests only to the exact bytes observed during the single bounded stream pass that
 * produced it. It does <strong>not</strong> prove EPUB validity and does <strong>not</strong>
 * guarantee that an independently reopened stream from the same Android {@code content://} URI will
 * yield the same bytes; Android integration must either bind publication validation and session
 * loading to the same bounded pass or revalidate the reopened pass against this fingerprint before
 * activating a session.
 *
 * <p>{@link #toString()} omits the digest hex string and formats only the byte length.
 */
public record ContentFingerprint(String sha256Hex, long byteLength) {

    public static final int SHA256_HEX_LENGTH = 64;

    public ContentFingerprint {
        Objects.requireNonNull(sha256Hex, "sha256Hex");
        if (!isLowercaseSha256Hex(sha256Hex)) {
            throw new IllegalArgumentException(
                    "sha256Hex must be 64 lowercase hexadecimal characters");
        }
        if (byteLength <= 0L) {
            throw new IllegalArgumentException("byteLength must be positive");
        }
    }

    private static boolean isLowercaseSha256Hex(String value) {
        if (value.length() != SHA256_HEX_LENGTH) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            boolean digit = ch >= '0' && ch <= '9';
            boolean lowerHex = ch >= 'a' && ch <= 'f';
            if (!digit && !lowerHex) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "ContentFingerprint[byteLength=" + byteLength + "]";
    }
}
