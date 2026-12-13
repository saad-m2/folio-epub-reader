package org.leafreader.android.core.credential;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Encodes canonical associated data binding a credential envelope to its provider, account, and
 * purpose.
 */
public final class CredentialAad {
    public static final String DOMAIN_SEPARATOR = "leaf.credential.aad.v1";
    public static final int MAX_AAD_BYTES = 256;

    private CredentialAad() {
    }

    public static byte[] encode(CredentialBinding binding) {
        Objects.requireNonNull(binding, "binding");
        byte[] domain = DOMAIN_SEPARATOR.getBytes(StandardCharsets.US_ASCII);
        byte[] provider = binding.providerId().getBytes(StandardCharsets.US_ASCII);
        byte[] account = binding.accountId().getBytes(StandardCharsets.UTF_8);
        byte[] purpose = binding.purpose().wireName().getBytes(StandardCharsets.US_ASCII);

        int length = domain.length
                + Short.BYTES + provider.length
                + Short.BYTES + account.length
                + Short.BYTES + purpose.length;
        ByteBuffer buffer = ByteBuffer.allocate(length);
        buffer.put(domain);
        putField(buffer, provider);
        putField(buffer, account);
        putField(buffer, purpose);

        byte[] encoded = buffer.array();
        if (encoded.length > MAX_AAD_BYTES) {
            throw new IllegalStateException("aad too large");
        }
        return encoded;
    }

    private static void putField(ByteBuffer buffer, byte[] field) {
        buffer.putShort((short) field.length);
        buffer.put(field);
    }
}
