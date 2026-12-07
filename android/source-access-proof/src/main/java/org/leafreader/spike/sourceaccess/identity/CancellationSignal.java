package org.leafreader.spike.sourceaccess.identity;

/**
 * Cooperative cancellation signal polled before and during bounded streaming reads.
 */
@FunctionalInterface
public interface CancellationSignal {

    /** A signal that is never cancelled. */
    CancellationSignal NEVER = () -> false;

    /** Returns {@code true} when the caller has requested cancellation. */
    boolean isCancelled();
}
