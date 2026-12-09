package org.leafreader.android.core.epub;

import java.io.IOException;
import java.io.InputStream;

/**
 * Opens a fresh bounded input stream for a candidate EPUB source.
 */
public interface BoundedInputSupplier {
    InputStream open() throws IOException;
}
