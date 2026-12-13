package org.leafreader.android.core.credential;

/**
 * Durable-store authorization gate for explicit one-time initial key provisioning.
 */
@FunctionalInterface
public interface CredentialProvisioningGate {
    Decision checkInitialProvisioning();

    enum Decision {
        ALLOW_NO_PRIOR_ENVELOPES,
        DENY_PRIOR_ENVELOPES_EXIST,
        DENY_STORE_UNAVAILABLE
    }
}
