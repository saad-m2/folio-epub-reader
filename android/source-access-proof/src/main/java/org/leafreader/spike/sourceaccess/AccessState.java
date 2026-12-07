package org.leafreader.spike.sourceaccess;

/**
 * Host-independent availability classification for one stored Android document reference.
 *
 * <p>The four required A02 states are {@link #READABLE}, {@link #TEMPORARILY_UNAVAILABLE},
 * {@link #PERMISSION_LOST}, and {@link #CONFIRMED_DELETED}. Only {@link #CONFIRMED_DELETED}
 * permits erasing the Leaf library record and progress; every other state preserves both.
 *
 * <p>{@link #TEMPORARILY_UNAVAILABLE} is the conservative retain state for offline, moved,
 * provider-exception, ambiguous missing, stale-verification, ownership-ambiguous, and unknown
 * evidence. {@link AccessDecision#reason()} identifies the specific evidence category.
 */
public enum AccessState {
    READABLE,
    TEMPORARILY_UNAVAILABLE,
    PERMISSION_LOST,
    CONFIRMED_DELETED
}
