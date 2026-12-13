package org.leafreader.android.core.credential;

import java.security.GeneralSecurityException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * In-process per-alias serialization coordinator for {@link CredentialKeyResolver}.
 */
public final class SerializedAliasKeyResolver implements CredentialKeyResolver {
    public static final Pattern ALIAS_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private static final ConcurrentHashMap<String, Object> ALIAS_LOCKS = new ConcurrentHashMap<>();

    private final String alias;
    private final Object aliasLock;
    private final Operations operations;

    public interface Operations {
        boolean containsAlias(String alias) throws GeneralSecurityException;

        void generateKey(String alias) throws GeneralSecurityException;

        CredentialKeyLookup loadExistingKey(String alias);
    }

    public SerializedAliasKeyResolver(String alias, Operations operations) {
        if (alias == null || !ALIAS_PATTERN.matcher(alias).matches()) {
            throw new IllegalArgumentException("alias");
        }
        this.alias = alias;
        this.aliasLock = ALIAS_LOCKS.computeIfAbsent(alias, ignored -> new Object());
        this.operations = Objects.requireNonNull(operations, "operations");
    }

    @Override
    public CredentialKeyLookup resolveExisting(CredentialBinding binding) {
        Objects.requireNonNull(binding, "binding");
        synchronized (aliasLock) {
            boolean exists;
            try {
                exists = operations.containsAlias(alias);
            } catch (GeneralSecurityException | RuntimeException e) {
                return CredentialKeyLookup.unavailable();
            }
            if (!exists) {
                return CredentialKeyLookup.absent();
            }
            return safeLoadExisting();
        }
    }

    @Override
    public CredentialKeyLookup ensureKeyIfAbsent(CredentialBinding binding) {
        Objects.requireNonNull(binding, "binding");
        synchronized (aliasLock) {
            boolean exists;
            try {
                exists = operations.containsAlias(alias);
            } catch (GeneralSecurityException | RuntimeException e) {
                return CredentialKeyLookup.unavailable();
            }
            if (!exists) {
                try {
                    operations.generateKey(alias);
                } catch (GeneralSecurityException | RuntimeException e) {
                    return CredentialKeyLookup.unavailable();
                }
            }
            return safeLoadExisting();
        }
    }

    private CredentialKeyLookup safeLoadExisting() {
        try {
            CredentialKeyLookup lookup = operations.loadExistingKey(alias);
            return lookup == null ? CredentialKeyLookup.unavailable() : lookup;
        } catch (RuntimeException e) {
            return CredentialKeyLookup.unavailable();
        }
    }
}
