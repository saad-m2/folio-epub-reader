package org.leafreader.credential.crypto;

/**
 * The stored value slot a credential envelope belongs to.
 *
 * <p>The purpose is part of the authenticated associated data, so an envelope sealed for one slot
 * cannot be opened as another slot of the same provider/account. The wire names are fixed and are
 * not caller-supplied: adding a purpose is a source change and therefore a format-compatibility
 * decision, not a runtime option.</p>
 */
public enum CredentialPurpose {
    /** A single provider API key (Microsoft, Traduck, DeepL). */
    API_KEY("api-key"),
    /** A provider secret paired with a key id (Lara access key secret). */
    API_SECRET("api-secret"),
    /** A provider application identifier (ZPK application id). */
    APPLICATION_ID("application-id"),
    /** A provider access key id (Lara access key id). */
    ACCESS_KEY_ID("access-key-id"),
    /** A provider region selector that is stored with the credential record. */
    ACCOUNT_REGION("account-region");

    private final String wireName;

    CredentialPurpose(String wireName) {
        this.wireName = wireName;
    }

    /** Returns the fixed ASCII token bound into the associated data. */
    public String wireName() {
        return wireName;
    }
}
