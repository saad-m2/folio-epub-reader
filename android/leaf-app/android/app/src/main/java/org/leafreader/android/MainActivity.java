package org.leafreader.android;

import android.os.Bundle;
import android.webkit.DownloadListener;
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.webkit.WebViewFeature;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    private static final String REASON_LISTENER_UNAVAILABLE_NATURAL = "listener_unavailable_natural";
    private static final String REASON_FAULT_LISTENER_UNAVAILABLE = "fault_injection:listener_unavailable";
    private static final String REASON_FAULT_LISTENER_REGISTRATION_FAILED = "fault_injection:listener_registration_failed";
    private static final String REASON_LEGACY_BRIDGE_REQUESTED = "legacy_bridge_requested";

    private LeafBridgeWebView blockedWebView;
    private boolean hasSavedInstanceStateOnCreate;
    private OnBackPressedCallback backPressedCallback;
    private boolean backEvaluationInFlight;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        this.hasSavedInstanceStateOnCreate = savedInstanceState != null;
        registerPlugin(LeafBridgePlugin.class);
        super.onCreate(savedInstanceState);

        backPressedCallback = new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (blockedWebView != null) {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    return;
                }
                if (getBridge() == null || getBridge().getWebView() == null) {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                    if (!isFinishing() && !isDestroyed() && backPressedCallback != null) {
                        backPressedCallback.setEnabled(true);
                    }
                    return;
                }
                if (backEvaluationInFlight) {
                    return;
                }
                backEvaluationInFlight = true;
                getBridge().getWebView().evaluateJavascript(
                        "(function(){ return typeof window.__leafHandleBack === 'function' ? window.__leafHandleBack() : false; })()",
                        result -> {
                            backEvaluationInFlight = false;
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            if (!"true".equals(result)) {
                                setEnabled(false);
                                getOnBackPressedDispatcher().onBackPressed();
                                if (!isFinishing() && !isDestroyed() && backPressedCallback != null) {
                                    backPressedCallback.setEnabled(true);
                                }
                            }
                        });
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backPressedCallback);
    }

    @Override
    public void onResume() {
        super.onResume();
        backEvaluationInFlight = false;
    }

    boolean hasSavedInstanceStateOnCreate() {
        return hasSavedInstanceStateOnCreate;
    }

    @Override
    protected void load() {
        LeafBridgeWebView webView = findViewById(com.getcapacitor.android.R.id.webview);
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(
                    String url,
                    String userAgent,
                    String contentDisposition,
                    String mimetype,
                    long contentLength) {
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
            webView.markStartupBlocked(REASON_LEGACY_BRIDGE_REQUESTED);
            showStartupBlocked(webView);
        }
    }

    private static void applyStartupGuardChecks(LeafBridgeWebView webView) {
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

    private void showStartupBlocked(LeafBridgeWebView webView) {
        blockedWebView = webView;
        setContentView(R.layout.bridge_unavailable);
        TextView reason = findViewById(R.id.tv_bridge_unavailable_reason);
        if (reason != null) {
            reason.setText(webView.getStartupBlockedReason());
        }
    }

    @Override
    public void onDestroy() {
        LeafBridgeWebView toDestroy = blockedWebView;
        blockedWebView = null;
        super.onDestroy();
        if (toDestroy != null) {
            toDestroy.destroy();
        }
    }
}
