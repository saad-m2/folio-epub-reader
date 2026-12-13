package org.leafreader.android.core.credential;

/**
 * Native key source for the credential cipher boundary.
 */
public interface CredentialKeyResolver {
    CredentialKeyLookup resolveExisting(CredentialBinding binding);

    CredentialKeyLookup ensureKeyIfAbsent(CredentialBinding binding);
}
