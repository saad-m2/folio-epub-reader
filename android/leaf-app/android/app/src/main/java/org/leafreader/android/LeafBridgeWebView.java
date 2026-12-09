package org.leafreader.android;

import android.content.Context;
import android.util.AttributeSet;
import android.webkit.WebViewClient;
import com.getcapacitor.CapacitorWebView;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public final class LeafBridgeWebView extends CapacitorWebView {

    private static final String DEFAULT_ALLOWED_ORIGIN = "https://localhost";
    private static final Set<String> ALLOWED_MAIN_FRAME_PATHS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("/", "/index.html")));
    private static final Set<String> ALLOWED_SUBRESOURCE_PATHS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("/styles.css", "/generated/app.js")));

    private final AtomicInteger blockedDownloads = new AtomicInteger();
    private volatile boolean legacyBridgeRequested;
    private volatile String startupBlockedReason;
    private volatile LeafGuardedWebViewClient guardClient;

    public LeafBridgeWebView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    public void setWebViewClient(WebViewClient client) {
        LeafGuardedWebViewClient guarded = new LeafGuardedWebViewClient(
                client,
                DEFAULT_ALLOWED_ORIGIN,
                ALLOWED_MAIN_FRAME_PATHS,
                ALLOWED_SUBRESOURCE_PATHS);
        super.setWebViewClient(guarded);
        guardClient = guarded;
    }

    LeafGuardedWebViewClient getGuardClient() {
        return guardClient;
    }

    @Override
    public void addJavascriptInterface(Object object, String name) {
        // Reject all direct JavaScript interface registrations (including Capacitor's
        // unused cookies and HTTP wrappers). Only legacy androidBridge fallback triggers
        // the fail-closed startup block.
        if ("androidBridge".equals(name)) {
            legacyBridgeRequested = true;
        }
    }

    boolean wasLegacyBridgeRequested() {
        return legacyBridgeRequested;
    }

    void recordBlockedDownload() {
        blockedDownloads.incrementAndGet();
    }

    long getBlockedDownloads() {
        return blockedDownloads.get();
    }

    void markStartupBlocked(String reason) {
        startupBlockedReason = reason;
    }

    String getStartupBlockedReason() {
        return startupBlockedReason;
    }

    @Override
    public void loadUrl(String url) {
        if (legacyBridgeRequested || startupBlockedReason != null) {
            return;
        }
        super.loadUrl(url);
    }

    @Override
    public void loadUrl(String url, Map<String, String> additionalHttpHeaders) {
        if (legacyBridgeRequested || startupBlockedReason != null) {
            return;
        }
        super.loadUrl(url, additionalHttpHeaders);
    }
}