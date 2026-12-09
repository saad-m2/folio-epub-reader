package org.leafreader.android.core.importflow;

import java.io.IOException;

/**
 * Persists validated cover bytes and returns an opaque cover key.
 */
public interface CoverPersistCallback {
    String saveCover(String bookId, String mime, byte[] bytes) throws IOException;

    void deleteCover(String bookId, String coverKey) throws IOException;
}
