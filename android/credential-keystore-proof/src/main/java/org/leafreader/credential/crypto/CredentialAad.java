package org.leafreader.credential.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Encodes the canonical associated data that binds a credential envelope to its provider, account,
 * and purpose.
 *
 * <p>Layout (all integers big-endian, all text UTF-8/ASCII):</p>
 *
 * <pre>
 * domain "leaf.credential.aad.v1"
 * uint16 provider byte length | provider bytes
 * uint16 account  byte length | account bytes
 * uint16 purpose  byte length | purpose bytes
 * </pre>
 *
 * <p>Length-prefixing removes concatenation ambiguity such as provider {@code "ab"} + account
 * {@code "c"} versus provider {@code "a"} + account {@code "bc"}. Identifiers are validated by
 * {@link CredentialBinding}, so this encoder cannot be handed unvalidated or over-long fields.</p>
 */
public final class CredentialAad {
    /** Fixed domain separator for envelope version 1 associated data. */
    public static final String DOMAIN_SEPARATOR = "leaf.credential.aad.v1";

    /** Upper bound on encoded associated data for a validated binding. */
    public static final int MAX_AAD_BYTES = 256;

    private CredentialAad() {
    }

    /**
     * Encodes associated data for a validated binding.
     *
     * @throws NullPointerException when {@code binding} is {@code null}
     */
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
            // Unreachable for a validated binding; fail closed rather than emit unbounded AAD.
            throw new IllegalStateException("aad too large");
        }
        return encoded;
    }

    private static void putField(ByteBuffer buffer, byte[] field) {
        buffer.putShort((short) field.length);
        buffer.put(field);
    }
}
