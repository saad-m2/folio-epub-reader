package org.leafreader.credential.crypto;

/**
 * Durable-store authorization gate for explicit one-time initial key provisioning.
 *
 * <p>Because a shared Keystore alias may protect multiple stored credential rows, generating a new
 * key when the alias is absent is safe only when the durable store has confirmed that no prior
 * credential envelopes exist for that alias scope. If prior envelopes exist (for example after an
 * incomplete backup/restore or device reset), provisioning must be denied so the caller surfaces a
 * reconnect/reset flow instead of silently re-keying.</p>
 *
 * <p>This gate is strictly fail-closed: only {@link Decision#ALLOW_NO_PRIOR_ENVELOPES} permits key
 * generation. Any other decision, {@code null}, or runtime exception denies provisioning without
 * touching the key resolver.</p>
 *
 * <p>Scope gap: this proof has no durable store. Production storage integration must hold a
 * durable transaction or exclusive store lock across checking for prior envelopes, provisioning
 * and sealing the initial record, and persisting that record.</p>
 */
@FunctionalInterface
public interface CredentialProvisioningGate {
    /** Checks whether the durable store authorizes one-time initial key provisioning. */
    Decision checkInitialProvisioning();

    /** Outcome of checking the durable store before explicit initial key provisioning. */
    enum Decision {
        /** Durable store confirmed zero prior envelopes exist for this key scope. */
        ALLOW_NO_PRIOR_ENVELOPES,
        /** Durable store has one or more prior envelopes; silent re-keying is forbidden. */
        DENY_PRIOR_ENVELOPES_EXIST,
        /** Durable store state could not be verified; fail closed. */
        DENY_STORE_UNAVAILABLE
    }
}
