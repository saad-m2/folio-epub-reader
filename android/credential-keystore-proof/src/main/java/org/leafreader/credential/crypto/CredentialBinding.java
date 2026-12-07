package org.leafreader.credential.crypto;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * The provider, account, and purpose a credential envelope is authenticated against.
 *
 * <p>Identifiers are validated and bounded before they can be encoded into associated data.
 * Validation messages name only the offending field, never the supplied value.</p>
 *
 * <p>Account identifiers are compared byte-for-byte as valid UTF-8; they are never trimmed,
 * case-folded, normalized, or Unicode-normalized. Callers that need stable account identity must
 * pass the same string bytes every time. Provider identifiers are restricted to lowercase ASCII so
 * that no case-folding rule can silently match two different bindings.</p>
 */
public final class CredentialBinding {
    /** Maximum accepted provider identifier length in bytes. */
    public static final int MAX_PROVIDER_ID_BYTES = 32;

    /** Maximum accepted account identifier length in UTF-8 bytes. */
    public static final int MAX_ACCOUNT_ID_BYTES = 128;

    private static final Pattern PROVIDER_PATTERN = Pattern.compile("[a-z][a-z0-9-]{0,31}");

    private final String providerId;
    private final String accountId;
    private final CredentialPurpose purpose;

    /**
     * Creates a binding.
     *
     * @throws IllegalArgumentException when an identifier is missing, malformed, not well-formed
     *     UTF-16, contains a control character, or exceeds its bound
     */
    public CredentialBinding(String providerId, String accountId, CredentialPurpose purpose) {
        this.providerId = requireProviderId(providerId);
        this.accountId = requireAccountId(accountId);
        if (purpose == null) {
            throw new IllegalArgumentException("purpose");
        }
        this.purpose = purpose;
    }

    /** Returns the validated lowercase provider identifier. */
    public String providerId() {
        return providerId;
    }

    /** Returns the validated account identifier exactly as supplied. */
    public String accountId() {
        return accountId;
    }

    /** Returns the bound value slot. */
    public CredentialPurpose purpose() {
        return purpose;
    }

    /** Returns the canonical authenticated associated data for this binding. */
    public byte[] aadBytes() {
        return CredentialAad.encode(this);
    }

    @Override
    public String toString() {
        // Provider/account identifiers are metadata, not secrets, but keep the default form quiet.
        return "CredentialBinding{" + providerId + "/" + purpose.wireName() + "}";
    }

    private static String requireProviderId(String value) {
        if (value == null || !PROVIDER_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("providerId");
        }
        return value;
    }

    private static String requireAccountId(String value) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("accountId");
        }
        for (int index = 0; index < value.length(); index++) {
            if (Character.isISOControl(value.charAt(index))) {
                throw new IllegalArgumentException("accountId");
            }
        }
        int encodedLength;
        try {
            CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            ByteBuffer encoded = encoder.encode(CharBuffer.wrap(value));
            encodedLength = encoded.remaining();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("accountId");
        }
        if (encodedLength > MAX_ACCOUNT_ID_BYTES) {
            throw new IllegalArgumentException("accountId");
        }
        return value;
    }
}
