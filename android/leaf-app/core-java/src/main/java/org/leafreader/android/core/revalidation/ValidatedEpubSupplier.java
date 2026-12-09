package org.leafreader.android.core.revalidation;

import org.leafreader.android.core.epub.EpubValidationResult;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.UriBindingRecord;

/**
 * Validates a changed source as an EPUB when a pre-open fingerprint mismatch is detected.
 * Implementations must use bounded validation and must not expose URIs/paths.
 */
public interface ValidatedEpubSupplier {
    EpubValidationResult validateChangedSource(LibraryBookRecord book, UriBindingRecord binding);
}