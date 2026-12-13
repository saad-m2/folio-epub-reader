package org.leafreader.android.core.credential;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * The provider, account, and purpose a credential envelope is authenticated against.
 */
public final class CredentialBinding {
    public static final int MAX_PROVIDER_ID_BYTES = 32;
    public static final int MAX_ACCOUNT_ID_BYTES = 128;

    private static final Pattern PROVIDER_PATTERN = Pattern.compile("[a-z][a-z0-9-]{0,31}");

    private final String providerId;
    private final String accountId;
    private final CredentialPurpose purpose;

    public CredentialBinding(String providerId, String accountId, CredentialPurpose purpose) {
        this.providerId = requireProviderId(providerId);
        this.accountId = requireAccountId(accountId);
        if (purpose == null) {
            throw new IllegalArgumentException("purpose");
        }
        this.purpose = purpose;
    }

    public String providerId() {
        return providerId;
    }

    public String accountId() {
        return accountId;
    }

    public CredentialPurpose purpose() {
        return purpose;
    }

    public byte[] aadBytes() {
        return CredentialAad.encode(this);
    }

    @Override
    public String toString() {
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
