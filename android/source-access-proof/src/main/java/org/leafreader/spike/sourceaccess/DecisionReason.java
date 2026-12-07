package org.leafreader.spike.sourceaccess;

/**
 * The specific evidence category behind an {@link AccessDecision}.
 *
 * <p>The reason keeps ambiguous evidence explicit even when the safe state is the shared
 * {@link AccessState#TEMPORARILY_UNAVAILABLE} retain state.
 */
public enum DecisionReason {
    READABLE,
    CONFIRMED_DELETION,
    PERMISSION_REVOKED,
    PROVIDER_ERROR,
    OFFLINE,
    MOVED,
    FILE_NOT_FOUND,
    EXISTS_FALSE,
    MISSING_ROW,
    NULL_RESULT,
    UNKNOWN_EVIDENCE,
    STALE_EVIDENCE,
    OWNERSHIP_AMBIGUOUS,
    CONTRADICTORY_EVIDENCE,
    ABSENCE_AUTHORITY_UNVERIFIED,
    NO_EVIDENCE
}
