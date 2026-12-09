package org.leafreader.android.core.revalidation;

import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.UriBindingRecord;

/**
 * Probes a bound source without exposing Android framework types to core Java.
 */
public interface SourceProbeAdapter {

    /**
     * Fast availability/grant probe. Must never read the whole book or download cloud files.
     */
    SourceProbeSignal probeAvailability(LibraryBookRecord book, UriBindingRecord binding);

    /**
     * Bounded pre-open probe. May stream the source to compute SHA-256 up to the allowed budget.
     * Must never read unbounded bytes.
     */
    SourceProbeSignal probeForOpen(LibraryBookRecord book, UriBindingRecord binding);
}