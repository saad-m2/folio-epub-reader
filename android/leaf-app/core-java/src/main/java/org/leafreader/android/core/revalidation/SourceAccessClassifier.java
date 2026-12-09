package org.leafreader.android.core.revalidation;

import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * Classifies source probe signals into safe library actions.
 *
 * <p>Production default authorizes ZERO authorities for automatic permanent erasure.
 * Automatic erasure is only possible for an explicitly trusted controlled/test provider
 * that supplies positive deletion evidence with an intact grant.
 */
public final class SourceAccessClassifier {

    public enum Action {
        KEEP_READABLE,
        MARK_PERMISSION_LOST,
        MARK_TEMPORARILY_UNAVAILABLE,
        MARK_RESTORED_NEEDS_RELINK,
        ERASE_CONFIRMED_DELETION
    }

    public static final class ClassificationDecision {
        private final Action action;

        private ClassificationDecision(Action action) {
            this.action = Objects.requireNonNull(action, "action");
        }

        public Action action() {
            return action;
        }

        @Override
        public String toString() {
            return "ClassificationDecision{action=" + action + "}";
        }
    }

    private final Set<String> trustedDeletionAuthorities;

    /**
     * Production default: no trusted deletion authorities. Automatic permanent erasure is NEVER
     * authorized for real/default Android providers.
     */
    public SourceAccessClassifier() {
        this.trustedDeletionAuthorities = Collections.emptySet();
    }

    private SourceAccessClassifier(Set<String> trustedDeletionAuthorities) {
        Set<String> copy = new HashSet<String>();
        for (String authority : trustedDeletionAuthorities) {
            if (authority == null || authority.isBlank()) {
                throw new IllegalArgumentException("trusted deletion authority must not be blank");
            }
            copy.add(authority);
        }
        this.trustedDeletionAuthorities = Collections.unmodifiableSet(copy);
    }

    /**
     * Controlled-test factory ONLY. Do not use in production Android host code.
     */
    public static SourceAccessClassifier forControlledTestAuthorities(Set<String> trustedAuthorities) {
        Objects.requireNonNull(trustedAuthorities, "trustedAuthorities");
        return new SourceAccessClassifier(trustedAuthorities);
    }

    public ClassificationDecision classify(SourceProbeSignal signal) {
        Objects.requireNonNull(signal, "signal");
        switch (signal.state()) {
            case READABLE:
                return decision(Action.KEEP_READABLE);
            case PERMISSION_REVOKED:
                return decision(Action.MARK_PERMISSION_LOST);
            case TEMPORARILY_UNAVAILABLE:
                return decision(Action.MARK_TEMPORARILY_UNAVAILABLE);
            case MISSING_BINDING:
                return decision(Action.MARK_RESTORED_NEEDS_RELINK);
            case POSITIVE_DELETION_CONFIRMED:
                // ONLY erase when the provider is explicitly trusted AND the grant is intact.
                // Untrusted or grant-missing positive-deletion claims are downgraded safely.
                if (signal.grantPersisted()
                        && trustedDeletionAuthorities.contains(signal.providerAuthority())) {
                    return decision(Action.ERASE_CONFIRMED_DELETION);
                }
                if (!signal.grantPersisted()) {
                    return decision(Action.MARK_PERMISSION_LOST);
                }
                return decision(Action.MARK_TEMPORARILY_UNAVAILABLE);
            default:
                // Defensive: unknown states never erase.
                return decision(Action.MARK_TEMPORARILY_UNAVAILABLE);
        }
    }

    private static ClassificationDecision decision(Action action) {
        return new ClassificationDecision(action);
    }
}