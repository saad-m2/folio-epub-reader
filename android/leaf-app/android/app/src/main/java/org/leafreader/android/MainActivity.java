package org.leafreader.android;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.ActionMode;
import android.webkit.DownloadListener;
import android.widget.TextView;
import androidx.activity.OnBackPressedCallback;
import androidx.webkit.WebViewFeature;
import com.getcapacitor.BridgeActivity;
import java.util.ArrayList;
import java.util.List;
import org.leafreader.android.core.importflow.ImportEntryPoint;

public class MainActivity extends BridgeActivity {

    private static final String REASON_LISTENER_UNAVAILABLE_NATURAL = "listener_unavailable_natural";
    private static final String REASON_FAULT_LISTENER_UNAVAILABLE = "fault_injection:listener_unavailable";
    private static final String REASON_FAULT_LISTENER_REGISTRATION_FAILED = "fault_injection:listener_registration_failed";
    private static final String REASON_LEGACY_BRIDGE_REQUESTED = "legacy_bridge_requested";

    private final Object pendingImportLock = new Object();
    private final List<PendingExternalImport> pendingExternalImports = new ArrayList<PendingExternalImport>();

    private LeafBridgeWebView blockedWebView;
    private boolean hasSavedInstanceStateOnCreate;
    private OnBackPressedCallback backPressedCallback;
    private boolean backEvaluationInFlight;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        this.hasSavedInstanceStateOnCreate = savedInstanceState != null;
        registerPlugin(LeafBridgePlugin.class);
        super.onCreate(savedInstanceState);
        Intent launchIntent = getIntent();
        boolean launchedFromHistory = launchIntent != null
                && (launchIntent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
        if (savedInstanceState == null && !launchedFromHistory) {
            enqueueExternalIntent(launchIntent);
        }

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
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (enqueueExternalIntent(intent)) {
            notifyWebViewPendingImports();
        }
    }

    private void notifyWebViewPendingImports() {
        if (blockedWebView != null || isFinishing() || isDestroyed()) {
            return;
        }
        if (getBridge() == null || getBridge().getWebView() == null) {
            return;
        }
        runOnUiThread(() -> {
            if (blockedWebView != null || isFinishing() || isDestroyed()) {
                return;
            }
            if (getBridge() != null && getBridge().getWebView() != null) {
                getBridge().getWebView().evaluateJavascript(
                        "(function(){ window.dispatchEvent(new Event('leaf-pending-imports')); })();",
                        null);
            }
        });
    }

    @Override
    public void onActionModeStarted(ActionMode mode) {
        super.onActionModeStarted(mode);
        if (mode == null || getBridge() == null) {
            return;
        }
        if (getBridge().getWebView() instanceof LeafBridgeWebView) {
            LeafBridgeWebView webView = (LeafBridgeWebView) getBridge().getWebView();
            if (webView.shouldSuppressSelectionMenu(mode.getMenu())) {
                mode.getMenu().clear();
            }
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        backEvaluationInFlight = false;
    }

    boolean hasSavedInstanceStateOnCreate() {
        return hasSavedInstanceStateOnCreate;
    }

    List<PendingExternalImport> drainPendingExternalImports() {
        synchronized (pendingImportLock) {
            if (pendingExternalImports.isEmpty()) {
                return java.util.Collections.emptyList();
            }
            List<PendingExternalImport> copy = new ArrayList<PendingExternalImport>(pendingExternalImports);
            pendingExternalImports.clear();
            return copy;
        }
    }

    private boolean enqueueExternalIntent(Intent intent) {
        if (intent == null) {
            return false;
        }
        String action = intent.getAction();
        if (action == null) {
            return false;
        }
        Uri uri = null;
        ImportEntryPoint entryPoint = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
            entryPoint = ImportEntryPoint.OPEN_WITH;
        } else if (Intent.ACTION_SEND.equals(action)) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            entryPoint = ImportEntryPoint.SHARE_TO_LEAF;
        } else {
            return false;
        }
        if (uri == null || entryPoint == null || !"content".equalsIgnoreCase(uri.getScheme())) {
            return false;
        }
        boolean persistableOffered = (intent.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0;
        synchronized (pendingImportLock) {
            pendingExternalImports.add(new PendingExternalImport(uri, entryPoint, persistableOffered));
        }
        return true;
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

    static final class PendingExternalImport {
        private final Uri uri;
        private final ImportEntryPoint entryPoint;
        private final boolean persistableFlagOffered;

        PendingExternalImport(Uri uri, ImportEntryPoint entryPoint, boolean persistableFlagOffered) {
            this.uri = uri;
            this.entryPoint = entryPoint;
            this.persistableFlagOffered = persistableFlagOffered;
        }

        Uri uri() {
            return uri;
        }

        ImportEntryPoint entryPoint() {
            return entryPoint;
        }

        boolean persistableFlagOffered() {
            return persistableFlagOffered;
        }
    }
}
