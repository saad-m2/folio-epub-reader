package org.leafreader.android.core.fonts;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure validation policy for optional HTTPS font downloads.
 */
public final class FontDownloadPolicy {

    public static final String PINNED_HOST = "raw.githubusercontent.com";

    private FontDownloadPolicy() {
    }

    public static URI validateDownloadUri(String originUrl) throws IOException {
        Objects.requireNonNull(originUrl, "originUrl");
        final URI uri;
        try {
            uri = new URI(originUrl);
        } catch (URISyntaxException e) {
            throw new IOException("Invalid font URL.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IOException("Only HTTPS font URLs are allowed.");
        }
        String host = uri.getHost();
        if (host == null || !PINNED_HOST.equals(host.toLowerCase(Locale.ROOT))) {
            throw new IOException("Font host is not allowed.");
        }
        if (uri.getPort() != -1 || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw new IOException("Font URL is invalid.");
        }
        return uri;
    }

    public static void validateResponseStatus(int responseCode) throws IOException {
        if (responseCode != HttpURLConnection.HTTP_OK) {
            throw new IOException("Unexpected font download response.");
        }
    }

    public static void validateContentLength(long declaredBytes, int maxBytes) throws IOException {
        if (declaredBytes > (long) maxBytes) {
            throw new IOException("Font download is too large.");
        }
    }

    public static void validateDownloadedTotal(long declaredBytes, int totalRead) throws IOException {
        if (declaredBytes >= 0L && (long) totalRead != declaredBytes) {
            throw new IOException("Font download size mismatch.");
        }
        if (totalRead <= 0) {
            throw new IOException("Font download was empty.");
        }
    }
}
