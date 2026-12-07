package org.leafreader.spike.sourceaccess;

import java.util.Objects;

/**
 * The safe outcome of classifying one document reference.
 *
 * <p>Derived flags encode the A02 rule directly: only {@link AccessState#CONFIRMED_DELETED}
 * erases the record and progress. No other state permits erasure.
 */
public record AccessDecision(AccessState state, DecisionReason reason) {

    public AccessDecision {
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(reason, "reason");
    }

    /** Keep the minimal library record and saved locator. */
    public boolean preserveRecord() {
        return state != AccessState.CONFIRMED_DELETED;
    }

    /**
     * Whether the caller may erase the library record, cached cover, and progress.
     *
     * <p>This slice only returns the decision. Transactional erasure, session invalidation, and
     * late-write rejection remain A02/A09 runtime work.
     */
    public boolean eraseRecordAndProgress() {
        return state == AccessState.CONFIRMED_DELETED;
    }

    public boolean canOpen() {
        return state == AccessState.READABLE;
    }

    /** The user must re-select or re-authorize the document. */
    public boolean requiresUserReauthorization() {
        return state == AccessState.PERMISSION_LOST;
    }
}
