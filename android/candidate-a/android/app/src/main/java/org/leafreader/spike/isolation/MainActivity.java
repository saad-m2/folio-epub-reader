package org.leafreader.spike.isolation;

import android.os.Bundle;
import android.webkit.DownloadListener;
import android.widget.TextView;
import androidx.webkit.WebViewFeature;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private static final String REASON_LISTENER_UNAVAILABLE_NATURAL = "listener_unavailable_natural";
    private static final String REASON_FAULT_LISTENER_UNAVAILABLE = "fault_injection:listener_unavailable";
    private static final String REASON_FAULT_LISTENER_REGISTRATION_FAILED = "fault_injection:listener_registration_failed";
    private static final String REASON_LEGACY_BRIDGE_REQUESTED = "legacy_bridge_requested";

    private ModernBridgeWebView blockedWebView;
    private boolean hasSavedInstanceStateOnCreate;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        this.hasSavedInstanceStateOnCreate = savedInstanceState != null;
        registerPlugin(SpikeControlPlugin.class);
        super.onCreate(savedInstanceState);
    }

    boolean hasSavedInstanceStateOnCreate() {
        return hasSavedInstanceStateOnCreate;
    }

    @Override
    protected void load() {
        ModernBridgeWebView webView = findViewById(com.getcapacitor.android.R.id.webview);
        // The disposable spike shell rejects downloads from any frame instead of handing
        // them to the system download manager.
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String fileName, long startTime) {
                // Intentionally no content is fetched: only the block is counted.
                webView.recordBlockedDownload();
            }
        });

        applyStartupGuardChecks(webView);
        if (webView.getStartupBlockedReason() != null) {
            showStartupBlocked(webView);
            return;
        }

        super.load();

        if (webView.wasLegacyBridgeRequested()) {
            // Preserve the forced-legacy behavior: the reader surface is replaced by
            // the failure screen and the WebView is destroyed with the activity.
            webView.markStartupBlocked(REASON_LEGACY_BRIDGE_REQUESTED);
            showStartupBlocked(webView);
        }
    }

    /**
     * Fail closed before publication content is loaded. The natural check mirrors the
     * modern-bridge requirement, and the isolated fault modes are compiled in only when
     * {@code -PleafFaultInject} explicitly selects them.
     */
    private static void applyStartupGuardChecks(ModernBridgeWebView webView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            webView.markStartupBlocked(REASON_LISTENER_UNAVAILABLE_NATURAL);
        }
        String faultMode = BuildConfig.LEAF_FAULT_INJECT_MODE;
        if ("listener_unavailable".equals(faultMode)) {
            webView.markStartupBlocked(REASON_FAULT_LISTENER_UNAVAILABLE);
        } else if ("listener_registration_failed".equals(faultMode)) {
            webView.markStartupBlocked(REASON_FAULT_LISTENER_REGISTRATION_FAILED);
        }
    }

    private void showStartupBlocked(ModernBridgeWebView webView) {
        blockedWebView = webView;
        setContentView(R.layout.bridge_unavailable);
        TextView reason = findViewById(R.id.tv_bridge_unavailable_reason);
        if (reason != null) reason.setText(webView.getStartupBlockedReason());
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (blockedWebView != null) blockedWebView.destroy();
    }
}
