package org.leafreader.spike.isolation;

import android.graphics.Bitmap;
import android.net.Uri;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fail-closed navigation and resource guard for the disposable Candidate A WebView.
 *
 * <p>The guard wraps the Capacitor bridge client installed by {@code Bridge}. It separates
 * app-local HTTPS asset requests from main-frame navigation and required internal reader
 * subframes/subresources, never delegates navigation callbacks to Capacitor's external-intent
 * router, and fails closed on unapproved schemes, paths, or empty local server responses.
 */
public final class GuardedWebViewClient extends WebViewClient {

    private static final String BLOCKED_MIME_TYPE = "text/plain";
    private static final String BLOCKED_REASON_PHRASE = "Forbidden";
    private static final String BLOCKED_CONTENT_SECURITY_POLICY = "sandbox; frame-ancestors 'none'";
    private static final String BLOCKED_CACHE_CONTROL = "no-store";
    private static final String DOWNLOAD_PROBE_PATH = "/__spike_download_probe__";
    private static final byte[] DOWNLOAD_PROBE_BODY = "LEAF_DOWNLOAD_PROBE".getBytes(StandardCharsets.UTF_8);

    private final WebViewClient delegate;
    private final Uri allowedOriginUri;
    private final Set<String> allowedMainFramePaths;
    private final Set<String> allowedSubframePaths;
    private final Set<String> allowedSubresourcePaths;
    private final AtomicInteger blockedNavigations = new AtomicInteger();
    private final AtomicInteger blockedResources = new AtomicInteger();

    public GuardedWebViewClient(
        WebViewClient delegate,
        String allowedOrigin,
        Set<String> allowedMainFramePaths,
        Set<String> allowedSubframePaths,
        Set<String> allowedSubresourcePaths
    ) {
        this.delegate = delegate;
        this.allowedOriginUri = allowedOrigin != null ? Uri.parse(allowedOrigin) : null;
        this.allowedMainFramePaths = allowedMainFramePaths != null
            ? Collections.unmodifiableSet(new HashSet<>(allowedMainFramePaths))
            : Collections.emptySet();
        this.allowedSubframePaths = allowedSubframePaths != null
            ? Collections.unmodifiableSet(new HashSet<>(allowedSubframePaths))
            : Collections.emptySet();
        this.allowedSubresourcePaths = allowedSubresourcePaths != null
            ? Collections.unmodifiableSet(new HashSet<>(allowedSubresourcePaths))
            : Collections.emptySet();
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        if (request == null || request.getUrl() == null) {
            blockedResources.incrementAndGet();
            return blockedResponse();
        }
        Uri url = request.getUrl();
        boolean isMainFrame = request.isForMainFrame();

        if (isAllowedDownloadProbeRequest(url, request.getMethod(), isMainFrame)) {
            // Synthetic download probe: only non-main-frame GET on the trusted origin.
            // Return an attachment response so Chromium WebView's own download pipeline
            // invokes DownloadListener.onDownloadStart on the UI thread without delegating
            // to the local asset server or allowing main-frame navigation away.
            return downloadProbeResponse();
        }

        if (isAllowedLocalHttpsRequest(url, request.getMethod(), isMainFrame)) {
            if (delegate == null) {
                blockedResources.incrementAndGet();
                return blockedResponse();
            }
            WebResourceResponse response = delegate.shouldInterceptRequest(view, request);
            if (response == null) {
                // Fail closed when the local asset server returns no response so WebView
                // never falls back to default network loading.
                blockedResources.incrementAndGet();
                return blockedResponse();
            }
            return response;
        }

        if (!isMainFrame && isAllowedInternalSubresource(url)) {
            // Allow WebView to resolve required in-memory reader subframes/subresources
            // directly without delegating to Capacitor's local server.
            return null;
        }

        blockedResources.incrementAndGet();
        return blockedResponse();
    }

    @Override
    public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        if (request == null || request.getUrl() == null) {
            blockedNavigations.incrementAndGet();
            return true;
        }
        if (isAllowedNavigation(request.getUrl(), request.isForMainFrame())) {
            // Permit allowlisted internal navigations directly in WebView; never delegate
            // to Capacitor's Bridge.launchIntent external-intent router.
            return false;
        }
        blockedNavigations.incrementAndGet();
        return true;
    }

    @Override
    @SuppressWarnings("deprecation")
    public boolean shouldOverrideUrlLoading(WebView view, String url) {
        // Modern Android uses the WebResourceRequest overload; fail closed if this is ever invoked.
        blockedNavigations.incrementAndGet();
        return true;
    }

    @Override
    public void onPageStarted(WebView view, String url, Bitmap favicon) {
        if (delegate != null) {
            delegate.onPageStarted(view, url, favicon);
        }
    }

    @Override
    public void onPageFinished(WebView view, String url) {
        if (delegate != null) {
            delegate.onPageFinished(view, url);
        }
    }

    @Override
    public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        if (delegate != null) {
            delegate.onReceivedError(view, request, error);
        }
    }

    @Override
    public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
        if (delegate != null) {
            delegate.onReceivedHttpError(view, request, errorResponse);
        }
    }

    @Override
    public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
        return delegate != null && delegate.onRenderProcessGone(view, detail);
    }

    @Override
    public void onPageCommitVisible(WebView view, String url) {
        if (delegate != null) {
            delegate.onPageCommitVisible(view, url);
        }
    }

    public long getBlockedNavigations() {
        return blockedNavigations.get();
    }

    public long getBlockedResources() {
        return blockedResources.get();
    }

    private boolean isAllowedNavigation(Uri url, boolean isMainFrame) {
        if (isMainFrame) {
            return isAllowedLocalHttpsUrl(url, allowedMainFramePaths);
        }
        return isAllowedLocalHttpsUrl(url, allowedSubframePaths)
            || isAllowedLocalBlobUrl(url)
            || isAllowedAboutFrameUrl(url);
    }

    private boolean isAllowedDownloadProbeRequest(Uri url, String method, boolean isMainFrame) {
        if (isMainFrame || method == null || !"GET".equalsIgnoreCase(method)) {
            return false;
        }
        if (!isAllowedLocalOrigin(url) || url.getEncodedQuery() != null) {
            return false;
        }
        String encodedPath = url.getEncodedPath();
        String decodedPath = url.getPath();
        if (encodedPath == null || decodedPath == null || !encodedPath.equals(decodedPath)) {
            return false;
        }
        return DOWNLOAD_PROBE_PATH.equals(encodedPath);
    }

    private boolean isAllowedLocalHttpsRequest(Uri url, String method, boolean isMainFrame) {
        if (method == null || !"GET".equalsIgnoreCase(method)) {
            return false;
        }
        Set<String> paths = isMainFrame ? allowedMainFramePaths : allowedSubresourcePaths;
        return isAllowedLocalHttpsUrl(url, paths);
    }

    private boolean isAllowedLocalHttpsUrl(Uri url, Set<String> paths) {
        if (!isAllowedLocalOrigin(url) || url.getEncodedQuery() != null) {
            return false;
        }
        String encodedPath = url.getEncodedPath();
        if (encodedPath == null || encodedPath.isEmpty()) {
            // Capacitor serves the shell at the bare trusted origin (https://localhost).
            encodedPath = "/";
        }
        String decodedPath = url.getPath();
        if (decodedPath == null || decodedPath.isEmpty()) {
            decodedPath = "/";
        }
        if (!encodedPath.equals(decodedPath)) {
            return false;
        }
        return paths.contains(encodedPath);
    }

    private boolean isAllowedLocalOrigin(Uri url) {
        if (url == null || allowedOriginUri == null) {
            return false;
        }
        if (url.getScheme() == null || url.getHost() == null || url.getUserInfo() != null) {
            return false;
        }
        if (allowedOriginUri.getScheme() == null || allowedOriginUri.getHost() == null) {
            return false;
        }
        return allowedOriginUri.getScheme().equalsIgnoreCase(url.getScheme())
            && allowedOriginUri.getHost().equalsIgnoreCase(url.getHost())
            && getEffectivePort(allowedOriginUri) == getEffectivePort(url);
    }

    private static int getEffectivePort(Uri uri) {
        int port = uri.getPort();
        if (port != -1) {
            return port;
        }
        String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            return 443;
        }
        if ("http".equalsIgnoreCase(scheme)) {
            return 80;
        }
        return -1;
    }

    private boolean isAllowedLocalBlobUrl(Uri url) {
        if (url == null || !"blob".equalsIgnoreCase(url.getScheme())) {
            return false;
        }
        String ssp = url.getSchemeSpecificPart();
        if (ssp == null || ssp.isEmpty()) {
            return false;
        }
        Uri inner = Uri.parse(ssp);
        if (!isAllowedLocalOrigin(inner)) {
            return false;
        }
        String innerPath = inner.getEncodedPath();
        return innerPath != null && innerPath.length() > 1 && innerPath.startsWith("/");
    }

    private boolean isAllowedAboutFrameUrl(Uri url) {
        if (url == null || !"about".equalsIgnoreCase(url.getScheme())) {
            return false;
        }
        if (url.getEncodedQuery() != null) {
            return false;
        }
        String ssp = url.getSchemeSpecificPart();
        return "blank".equals(ssp) || "srcdoc".equals(ssp);
    }

    private boolean isAllowedInternalSubresource(Uri url) {
        return isAllowedLocalBlobUrl(url)
            || isAllowedAboutFrameUrl(url)
            || isAllowedDataSubresourceUrl(url);
    }

    private boolean isAllowedDataSubresourceUrl(Uri url) {
        if (url == null || !"data".equalsIgnoreCase(url.getScheme())) {
            return false;
        }
        String ssp = url.getSchemeSpecificPart();
        if (ssp == null) {
            return false;
        }
        String lower = ssp.toLowerCase(Locale.ROOT);
        return lower.startsWith("image/")
            || lower.startsWith("font/")
            || lower.startsWith("application/font-");
    }

    private WebResourceResponse blockedResponse() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Security-Policy", BLOCKED_CONTENT_SECURITY_POLICY);
        headers.put("Cache-Control", BLOCKED_CACHE_CONTROL);
        return new WebResourceResponse(
            BLOCKED_MIME_TYPE,
            "UTF-8",
            403,
            BLOCKED_REASON_PHRASE,
            headers,
            new ByteArrayInputStream(new byte[0])
        );
    }

    private WebResourceResponse downloadProbeResponse() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Content-Disposition", "attachment; filename=\"probe.bin\"");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Cache-Control", "no-store");
        headers.put("Content-Security-Policy", "default-src 'none'; sandbox allow-downloads; frame-ancestors 'self'");
        return new WebResourceResponse(
            "application/octet-stream",
            "UTF-8",
            200,
            "OK",
            headers,
            new ByteArrayInputStream(DOWNLOAD_PROBE_BODY)
        );
    }
}
