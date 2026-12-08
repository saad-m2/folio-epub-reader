package org.leafreader.spike.sourceaccess.erasure;

import java.util.Objects;
import org.leafreader.spike.sourceaccess.AccessDecision;

/**
 * Result of a revalidation pass for one stored record.
 */
public record RevalidationOutcome(
        Status status,
        AccessDecision decision,
        boolean recordPresent,
        boolean progressPreserved) {

    public enum Status {
        NO_SUCH_BOOK,
        PRESERVED,
        ERASED_CONFIRMED_DELETION,
        ERASE_ROLLED_BACK
    }

    public RevalidationOutcome {
        Objects.requireNonNull(status, "status");
        if (status == Status.NO_SUCH_BOOK) {
            if (decision != null) {
                throw new IllegalArgumentException("decision must be null for NO_SUCH_BOOK");
            }
        } else {
            Objects.requireNonNull(decision, "decision");
        }
    }

    public static RevalidationOutcome noSuchBook() {
        return new RevalidationOutcome(Status.NO_SUCH_BOOK, null, false, false);
    }

    public static RevalidationOutcome preserved(AccessDecision decision) {
        return new RevalidationOutcome(Status.PRESERVED, decision, true, true);
    }

    public static RevalidationOutcome erased(AccessDecision decision) {
        return new RevalidationOutcome(Status.ERASED_CONFIRMED_DELETION, decision, false, false);
    }

    public static RevalidationOutcome eraseRolledBack(AccessDecision decision) {
        return new RevalidationOutcome(Status.ERASE_ROLLED_BACK, decision, true, true);
    }
}