package org.leafreader.android.core.credential;

/**
 * Stored value slot bound into credential envelope AAD.
 */
public enum CredentialPurpose {
    API_KEY("api-key"),
    API_SECRET("api-secret"),
    APPLICATION_ID("application-id"),
    ACCESS_KEY_ID("access-key-id"),
    ACCOUNT_REGION("account-region"),
    ACCOUNT_PAYLOAD("account-payload"),
    PEER_IDENTITY("peer-identity");

    private final String wireName;

    CredentialPurpose(String wireName) {
        this.wireName = wireName;
    }

    public String wireName() {
        return wireName;
    }
}
