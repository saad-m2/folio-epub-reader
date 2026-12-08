package org.leafreader.spike.isolation;

import android.webkit.WebView;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.concurrent.atomic.AtomicInteger;

@CapacitorPlugin(name = "SpikeControl")
public class SpikeControlPlugin extends Plugin {
    private final AtomicInteger pingCount = new AtomicInteger();

    @PluginMethod
    public void ping(PluginCall call) {
        pingCount.incrementAndGet();
        JSObject response = new JSObject();
        response.put("ok", true);
        call.resolve(response);
    }

    @PluginMethod
    public void getGuardStats(PluginCall call) {
        Bridge bridge = getBridge();
        WebView webView = bridge != null ? bridge.getWebView() : null;
        if (!(webView instanceof ModernBridgeWebView)) {
            call.reject("Guarded WebView is not attached.");
            return;
        }
        ModernBridgeWebView modernWebView = (ModernBridgeWebView) webView;
        GuardedWebViewClient guard = modernWebView.getGuardClient();
        if (guard == null) {
            call.reject("Navigation and resource guard is not installed.");
            return;
        }
        JSObject response = new JSObject();
        response.put("ok", true);
        response.put("blockedNavigations", guard.getBlockedNavigations());
        response.put("blockedResources", guard.getBlockedResources());
        response.put("blockedDownloads", modernWebView.getBlockedDownloads());
        response.put("pingCount", pingCount.get());
        call.resolve(response);
    }
}
