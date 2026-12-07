package org.leafreader.spike.archivebudget;

/** Cooperative cancellation polled by the scanner between bounded read/inflate steps. */
@FunctionalInterface
public interface CancellationSignal {
    CancellationSignal NEVER = () -> false;

    boolean isCancelled();
}
