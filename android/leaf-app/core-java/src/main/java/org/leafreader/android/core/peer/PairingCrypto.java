package org.leafreader.android.core.peer;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class PairingCrypto {
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String INIT_PREFIX = "leaf-pair-v1:init:";
    private static final String RESP_PREFIX = "leaf-pair-v1:resp:";
    private static final byte[] SAS_INFO = "leaf-pair-v1:sas".getBytes(StandardCharsets.UTF_8);
    private static final Pattern HEX_64_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();

    private PairingCrypto() {
    }

    public static byte[] generatePairingSecret() {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        return secret;
    }

    public static String computeInitiatorProof(
        byte[] pairingSecret,
        String androidEndpointId,
        String desktopEndpointId
    ) {
        validateInputs(pairingSecret, androidEndpointId, desktopEndpointId);
        byte[] message = (INIT_PREFIX + androidEndpointId + ":" + desktopEndpointId)
            .getBytes(StandardCharsets.UTF_8);
        return toLowerHex(hmacSha256(pairingSecret, message));
    }

    public static String computeResponderProof(
        byte[] pairingSecret,
        String desktopEndpointId,
        String androidEndpointId
    ) {
        validateInputs(pairingSecret, desktopEndpointId, androidEndpointId);
        byte[] message = (RESP_PREFIX + desktopEndpointId + ":" + androidEndpointId)
            .getBytes(StandardCharsets.UTF_8);
        return toLowerHex(hmacSha256(pairingSecret, message));
    }

    public static boolean verifyHexProofConstantTime(String expectedHex, String actualHex) {
        if (expectedHex == null || actualHex == null) {
            return false;
        }
        if (!HEX_64_PATTERN.matcher(expectedHex).matches() || !HEX_64_PATTERN.matcher(actualHex).matches()) {
            return false;
        }
        byte[] expected = decodeHex32(expectedHex);
        byte[] actual = decodeHex32(actualHex);
        return MessageDigest.isEqual(expected, actual);
    }

    public static String derivePairingSas(
        byte[] pairingSecret,
        String androidEndpointId,
        String desktopEndpointId
    ) {
        validateInputs(pairingSecret, androidEndpointId, desktopEndpointId);
        byte[] salt = (androidEndpointId + ":" + desktopEndpointId).getBytes(StandardCharsets.UTF_8);
        byte[] prk = hmacSha256(salt, pairingSecret);
        byte[] expandInput = new byte[SAS_INFO.length + 1];
        System.arraycopy(SAS_INFO, 0, expandInput, 0, SAS_INFO.length);
        expandInput[SAS_INFO.length] = 0x01;
        byte[] okm = hmacSha256(prk, expandInput);
        long value = ((okm[0] & 0xFFL) << 24)
            | ((okm[1] & 0xFFL) << 16)
            | ((okm[2] & 0xFFL) << 8)
            | (okm[3] & 0xFFL);
        long sixDigits = value % 1_000_000L;
        return String.format(Locale.ROOT, "%06d", sixDigits);
    }

    private static void validateInputs(byte[] pairingSecret, String firstEndpointId, String secondEndpointId) {
        if (pairingSecret == null || pairingSecret.length != 32) {
            throw new IllegalArgumentException("Pairing secret must be 32 bytes");
        }
        if (!PairingTicket.isValidEndpointId(firstEndpointId) || !PairingTicket.isValidEndpointId(secondEndpointId)) {
            throw new IllegalArgumentException("Endpoint IDs must be 64-character lowercase hex strings");
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(key, HMAC_ALGORITHM));
            return mac.doFinal(data);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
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

    private static byte[] decodeHex32(String hex) {
        byte[] out = new byte[32];
        for (int i = 0; i < 32; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
