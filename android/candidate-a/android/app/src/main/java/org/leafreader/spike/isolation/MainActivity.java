package org.leafreader.spike.isolation;

import android.os.Bundle;
import android.webkit.DownloadListener;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private ModernBridgeWebView blockedWebView;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(SpikeControlPlugin.class);
        super.onCreate(savedInstanceState);
    }

    @Override
    protected void load() {
        ModernBridgeWebView webView = findViewById(com.getcapacitor.android.R.id.webview);
        // The disposable spike shell rejects downloads from any frame instead of handing
        // them to the system download manager.
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String fileName, long startTime) {
                // Intentionally no-op: downloads are denied in the disposable spike shell.
            }
        });
        super.load();
        if (webView.wasLegacyBridgeRequested()) {
            blockedWebView = webView;
            setContentView(R.layout.bridge_unavailable);
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (blockedWebView != null) blockedWebView.destroy();
    }
}
