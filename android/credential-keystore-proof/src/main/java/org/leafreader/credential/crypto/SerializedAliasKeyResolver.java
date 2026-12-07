package org.leafreader.credential.crypto;

import java.security.GeneralSecurityException;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * In-process per-alias serialization coordinator for {@link CredentialKeyResolver}.
 *
 * <p>Serializes alias lookup, initialization, and key generation for the same alias across all
 * resolver instances within one JVM/Android process. Two concurrent first-provisioning calls on
 * separate resolver instances for the same alias therefore execute strictly one after the other:
 * the first observes the alias absent and generates the key; the second observes the alias present
 * and returns the existing key without overwriting it.</p>
 *
 * <p><b>Production boundary:</b> production code must back this coordinator only with
 * {@code AndroidKeystoreCredentialKeyResolver} (AndroidKeyStore-only native key generation). The
 * {@link Operations} seam exists solely to keep this coordination logic testable on a plain JVM
 * without {@code android.jar}.</p>
 *
 * <p><b>Multi-process scope gap:</b> the per-alias lock is process-local. It does not serialize
 * across separate OS processes sharing the same Android Keystore alias. Production integration
 * must enforce single-process credential ownership or cross-process durable locking.</p>
 */
public final class SerializedAliasKeyResolver implements CredentialKeyResolver {
    /** Allowed alias token pattern, shared with the Android Keystore adapter. */
    public static final Pattern ALIAS_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private static final ConcurrentHashMap<String, Object> ALIAS_LOCKS = new ConcurrentHashMap<>();

    private final String alias;
    private final Object aliasLock;
    private final Operations operations;

    /**
     * Narrow backend seam for keystore alias operations.
     *
     * <p>All methods are invoked only while holding the process-wide monitor for the resolver's
     * alias.</p>
     */
    public interface Operations {
        /** Returns whether an entry currently exists under {@code alias}. */
        boolean containsAlias(String alias) throws GeneralSecurityException;

        /** Generates a new non-exportable key under {@code alias}; called only when absent. */
        void generateKey(String alias) throws GeneralSecurityException;

        /** Loads the existing key entry under {@code alias} without creating or replacing it. */
        CredentialKeyLookup loadExistingKey(String alias);
    }

    /**
     * Creates a serialized resolver bound to one validated alias and backend operations.
     *
     * @throws IllegalArgumentException when {@code alias} is null or not a bounded
     *     {@code [A-Za-z0-9._-]} token; the invalid value is never echoed
     */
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
