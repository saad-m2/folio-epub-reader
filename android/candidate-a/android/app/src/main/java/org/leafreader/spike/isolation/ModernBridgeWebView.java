package org.leafreader.spike.isolation;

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

public final class ModernBridgeWebView extends CapacitorWebView {
    private static final String DEFAULT_ALLOWED_ORIGIN = "https://localhost";
    private static final Set<String> ALLOWED_MAIN_FRAME_PATHS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "/",
        "/index.html"
    )));
    private static final Set<String> ALLOWED_SUBFRAME_PATHS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "/fixture.html",
        "/hostile-fixture.html",
        "/__spike_download_probe__"
    )));
    private static final Set<String> ALLOWED_SUBRESOURCE_PATHS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "/fixture.html",
        "/hostile-fixture.html",
        "/probe.js",
        "/generated/sample.epub",
        "/generated/sample-epub2.epub",
        "/generated/reader-checkpoint.js"
    )));

    private final AtomicInteger blockedDownloads = new AtomicInteger();
    private boolean legacyBridgeRequested;
    private volatile String startupBlockedReason;
    private volatile GuardedWebViewClient guardClient;

    public ModernBridgeWebView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    public void setWebViewClient(WebViewClient client) {
        // Wrap the Capacitor bridge client with the fail-closed allowlist guard so that
        // unapproved navigation or resource requests never reach bridge intent forwarding.
        GuardedWebViewClient guarded = new GuardedWebViewClient(
            client,
            DEFAULT_ALLOWED_ORIGIN,
            ALLOWED_MAIN_FRAME_PATHS,
            ALLOWED_SUBFRAME_PATHS,
            ALLOWED_SUBRESOURCE_PATHS
        );
        super.setWebViewClient(guarded);
        guardClient = guarded;
    }

    GuardedWebViewClient getGuardClient() {
        return guardClient;
    }

    @Override
    public void addJavascriptInterface(Object object, String name) {
        // The probe uses the modern message listener only. Capacitor also
        // requests direct interfaces for its unused cookies and HTTP wrappers.
        if ("androidBridge".equals(name)) legacyBridgeRequested = true;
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
        // Capacitor registers its transport before it calls loadUrl. Block loading once
        // the startup guard has failed so no WebView or publication content is exposed.
        if (legacyBridgeRequested || startupBlockedReason != null) return;
        super.loadUrl(url);
    }

    @Override
    public void loadUrl(String url, Map<String, String> additionalHttpHeaders) {
        if (legacyBridgeRequested || startupBlockedReason != null) return;
        super.loadUrl(url, additionalHttpHeaders);
    }
}
