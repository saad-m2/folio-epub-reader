package org.leafreader.android.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import org.leafreader.android.core.fonts.FontBytesDownloader;
import org.leafreader.android.core.fonts.FontCatalogManager;
import org.leafreader.android.core.fonts.FontDownloadPolicy;

public final class AndroidFontHttpsDownloader implements FontBytesDownloader {

    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 20_000;

    @Override
    public byte[] download(String originUrl) throws IOException {
        URI uri = FontDownloadPolicy.validateDownloadUri(originUrl);

        URL url = uri.toURL();
        HttpsURLConnection connection = null;
        InputStream in = null;
        try {
            HttpURLConnection raw = (HttpURLConnection) url.openConnection();
            if (!(raw instanceof HttpsURLConnection)) {
                throw new IOException("Only HTTPS connections are allowed.");
            }
            connection = (HttpsURLConnection) raw;
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestMethod("GET");
            connection.setUseCaches(false);
            connection.connect();

            int code = connection.getResponseCode();
            FontDownloadPolicy.validateResponseStatus(code);

            long declared = connection.getContentLengthLong();
            FontDownloadPolicy.validateContentLength(declared, FontCatalogManager.MAX_FONT_BYTES);

            in = connection.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(declared > 0L ? (int) Math.min(declared, (long) FontCatalogManager.MAX_FONT_BYTES) : 16 * 1024);
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > FontCatalogManager.MAX_FONT_BYTES) {
                    throw new IOException("Font download is too large.");
                }
                out.write(buffer, 0, read);
            }
            FontDownloadPolicy.validateDownloadedTotal(declared, total);
            return out.toByteArray();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // No sensitive details.
                }
            }
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}