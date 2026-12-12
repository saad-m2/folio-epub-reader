package org.leafreader.android.core.fonts;

import java.io.IOException;

public interface FontBytesDownloader {
    byte[] download(String originUrl) throws IOException;
}