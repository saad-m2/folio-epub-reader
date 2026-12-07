package org.leafreader.credential.crypto;

/**
 * Native key source for the credential cipher boundary.
 *
 * <p>Implementations must strictly separate existing-key access from explicit one-time
 * provisioning:</p>
 *
 * <ul>
 *   <li>{@link #resolveExisting(CredentialBinding)} must never create, rotate, replace, or delete
 *       a key. It is used for both {@link CredentialCipher#open} and default
 *       {@link CredentialCipher#seal} (including updates). If the key is absent or invalidated it
 *       reports that status so the caller can surface a reconnect/reset state rather than silently
 *       re-keying a shared alias while prior envelopes exist.</li>
 *   <li>{@link #ensureKeyIfAbsent(CredentialBinding)} may create a key only when no entry exists
 *       for the alias, and must serialize lookup, initialization, and generation per alias across
 *       resolver instances in the same process so concurrent first setup cannot overwrite a newly
 *       generated key. It must never replace an existing or invalidated entry, and must only be
 *       invoked by an explicit one-time provisioning flow authorized by the durable store when no
 *       prior envelopes exist.</li>
 * </ul>
 *
 * <p>Implementations must not throw for expected unavailability; they return a status. The cipher
 * boundary still guards against unexpected runtime exceptions without propagating their
 * message or cause.</p>
 */
public interface CredentialKeyResolver {
    /**
     * Resolves an already-existing key for opening or sealing/updating a credential; never creates
     * a key.
     */
    CredentialKeyLookup resolveExisting(CredentialBinding binding);

    /**
     * Explicitly provisions a key when the alias is absent, serialized per alias in-process; never
     * replaces an existing or invalidated key.
     */
    CredentialKeyLookup ensureKeyIfAbsent(CredentialBinding binding);
}
