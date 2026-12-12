package org.leafreader.android.core.fonts;

import java.io.IOException;

public interface FontAssetStorage {
    byte[] readBundledAsset(String assetPath) throws IOException;
    boolean exists(String fileKey);
    byte[] read(String fileKey) throws IOException;
    void writeAtomically(String fileKey, byte[] bytes) throws IOException;
    void deleteIfPresent(String fileKey) throws IOException;
    void writeLicenseAtomically(String fileKey, String text) throws IOException;
}