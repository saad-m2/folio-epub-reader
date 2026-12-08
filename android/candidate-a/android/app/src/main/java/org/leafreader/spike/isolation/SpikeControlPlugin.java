package org.leafreader.spike.isolation;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.WebView;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

@CapacitorPlugin(name = "SpikeControl")
public class SpikeControlPlugin extends Plugin {
    private static final String PREFS_NAME = "leaf_spike_a04_checkpoint";
    private static final String KEY_CHECKPOINT = "checkpoint_json";
    private static final int MAX_TRANSLATION_CHARS = 512;
    private static final long STUB_TRANSLATION_DELAY_MS = 200L;
    private static final int MAX_TRACKED_COMPLETED_REQUESTS = 128;

    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private final AtomicInteger pingCount = new AtomicInteger();
    private final AtomicInteger stubTranslationStartedCount = new AtomicInteger();
    private final AtomicInteger stubTranslationCompletedCount = new AtomicInteger();
    private final AtomicInteger stubTranslationCancelledCount = new AtomicInteger();
    private final ConcurrentHashMap<String, AtomicBoolean> stubTranslationCancelled = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> stubTranslationCompleted = new ConcurrentHashMap<>();
    private final ExecutorService stubTranslationExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "leaf-spike-stub-translate");
            thread.setDaemon(true);
            return thread;
        }
    });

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

    @PluginMethod
    public void getLaunchState(PluginCall call) {
        boolean hasSavedInstanceState = false;
        Activity activity = getActivity();
        if (activity instanceof MainActivity) {
            hasSavedInstanceState = ((MainActivity) activity).hasSavedInstanceStateOnCreate();
        }
        boolean checkpointExists = getCheckpointPrefs().contains(KEY_CHECKPOINT);
        JSObject response = new JSObject();
        response.put("ok", true);
        response.put("hasSavedInstanceState", hasSavedInstanceState);
        response.put("openBook", hasSavedInstanceState && checkpointExists ? "restored" : "none");
        call.resolve(response);
    }

    @PluginMethod
    public void saveCheckpoint(PluginCall call) {
        JSObject payload = call.getData();
        if (payload == null) {
            call.reject("Checkpoint payload is required.");
            return;
        }
        if (containsForbiddenTextKey(payload)) {
            call.reject("Checkpoint payload must not contain selectionText or translationText.");
            return;
        }

        String bookId = payload.getString("bookId");
        String cfiOrSection = payload.getString("cfiOrSection");
        if (bookId == null || bookId.trim().isEmpty()) {
            call.reject("Checkpoint bookId is required.");
            return;
        }
        if (cfiOrSection == null || cfiOrSection.trim().isEmpty()) {
            call.reject("Checkpoint cfiOrSection is required.");
            return;
        }
        Integer progressPercent = getIntegerValue(payload, "progressPercent");
        if (progressPercent == null || progressPercent < 0 || progressPercent > 100) {
            call.reject("Checkpoint progressPercent must be an integer between 0 and 100.");
            return;
        }

        JSONObject appearance = payload.optJSONObject("appearance");
        if (appearance == null) {
            call.reject("Checkpoint appearance object is required.");
            return;
        }
        if (containsForbiddenTextKey(appearance)) {
            call.reject("Checkpoint payload must not contain selectionText or translationText.");
            return;
        }

        JSObject safeAppearance = new JSObject();
        copyAppearanceField(appearance, safeAppearance, "theme");
        copyAppearanceField(appearance, safeAppearance, "fontSizePx");
        copyAppearanceField(appearance, safeAppearance, "lineHeight");

        JSObject safeCheckpoint = new JSObject();
        safeCheckpoint.put("bookId", bookId);
        safeCheckpoint.put("cfiOrSection", cfiOrSection);
        safeCheckpoint.put("progressPercent", progressPercent);
        safeCheckpoint.put("appearance", safeAppearance);

        boolean stored = getCheckpointPrefs().edit().putString(KEY_CHECKPOINT, safeCheckpoint.toString()).commit();
        if (!stored) {
            call.reject("Checkpoint could not be stored.");
            return;
        }
        JSObject response = new JSObject();
        response.put("ok", true);
        call.resolve(response);
    }

    @PluginMethod
    public void loadCheckpoint(PluginCall call) {
        String raw = getCheckpointPrefs().getString(KEY_CHECKPOINT, null);
        JSObject response = new JSObject();
        response.put("ok", true);
        if (raw == null) {
            response.put("found", false);
            call.resolve(response);
            return;
        }
        try {
            JSONObject checkpoint = new JSONObject(raw);
            response.put("found", true);
            response.put("checkpoint", checkpoint);
            call.resolve(response);
        } catch (Exception e) {
            call.reject("Stored checkpoint could not be read.");
        }
    }

    @PluginMethod
    public void clearCheckpoint(PluginCall call) {
        boolean cleared = getCheckpointPrefs().edit().remove(KEY_CHECKPOINT).commit();
        if (!cleared) {
            call.reject("Checkpoint could not be cleared.");
            return;
        }
        JSObject response = new JSObject();
        response.put("ok", true);
        call.resolve(response);
    }

    @PluginMethod
    public void stubTranslate(PluginCall call) {
        if (destroyed.get()) {
            call.reject("Stub translation executor is shut down.");
            return;
        }
        String requestId = call.getString("requestId");
        String sourceText = call.getString("sourceText");
        if (requestId == null || requestId.trim().isEmpty()) {
            call.reject("requestId is required.");
            return;
        }
        if (sourceText == null || sourceText.trim().isEmpty()) {
            call.reject("sourceText is required.");
            return;
        }
        if (sourceText.length() > MAX_TRANSLATION_CHARS) {
            call.reject("sourceText exceeds the 512 character limit.");
            return;
        }

        AtomicBoolean cancelledFlag = stubTranslationCancelled.computeIfAbsent(requestId, key -> new AtomicBoolean(false));
        stubTranslationStartedCount.incrementAndGet();

        try {
            stubTranslationExecutor.execute(() -> {
                boolean interrupted = false;
                try {
                    Thread.sleep(STUB_TRANSLATION_DELAY_MS);
                } catch (InterruptedException e) {
                    interrupted = true;
                    Thread.currentThread().interrupt();
                }

                if (destroyed.get()) {
                    stubTranslationCancelled.remove(requestId);
                    call.reject("Stub translation aborted during plugin teardown.");
                    return;
                }

                boolean cancelled = interrupted || cancelledFlag.get();
                stubTranslationCancelled.remove(requestId);
                JSObject response = new JSObject();
                response.put("ok", true);
                response.put("requestId", requestId);
                response.put("cancelled", cancelled);
                if (cancelled) {
                    stubTranslationCancelledCount.incrementAndGet();
                    response.put("translatedText", "");
                } else {
                    if (stubTranslationCompleted.size() >= MAX_TRACKED_COMPLETED_REQUESTS) {
                        stubTranslationCompleted.clear();
                    }
                    stubTranslationCompleted.put(requestId, Boolean.TRUE);
                    stubTranslationCompletedCount.incrementAndGet();
                    response.put("translatedText", buildStubTranslation(sourceText));
                }
                // Never log sourceText or translatedText.
                call.resolve(response);
            });
        } catch (RejectedExecutionException e) {
            stubTranslationCancelled.remove(requestId);
            call.reject("Stub translation executor is shut down.");
        }
    }

    @PluginMethod
    public void cancelStubTranslate(PluginCall call) {
        String requestId = call.getString("requestId");
        if (requestId == null || requestId.trim().isEmpty()) {
            call.reject("requestId is required.");
            return;
        }
        if (stubTranslationCompleted.containsKey(requestId)) {
            JSObject response = new JSObject();
            response.put("ok", true);
            response.put("requestId", requestId);
            response.put("cancelled", false);
            call.resolve(response);
            return;
        }
        stubTranslationCancelled.computeIfAbsent(requestId, key -> new AtomicBoolean(false)).set(true);
        JSObject response = new JSObject();
        response.put("ok", true);
        response.put("requestId", requestId);
        response.put("cancelled", true);
        call.resolve(response);
    }

    @PluginMethod
    public void getStubTranslationStats(PluginCall call) {
        JSObject response = new JSObject();
        response.put("ok", true);
        response.put("startedCount", stubTranslationStartedCount.get());
        response.put("completedCount", stubTranslationCompletedCount.get());
        response.put("cancelledCount", stubTranslationCancelledCount.get());
        call.resolve(response);
    }

    private SharedPreferences getCheckpointPrefs() {
        return getContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static boolean containsForbiddenTextKey(Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if (isForbiddenTextKey(key)) {
                    return true;
                }
                Object child = object.opt(key);
                if (containsForbiddenTextKey(child)) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof org.json.JSONArray) {
            org.json.JSONArray array = (org.json.JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                if (containsForbiddenTextKey(array.opt(i))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isForbiddenTextKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT);
        return "selectiontext".equals(normalized) || "translationtext".equals(normalized);
    }

    private static Integer getIntegerValue(JSObject payload, String key) {
        Object value = payload.opt(key);
        if (value instanceof Integer) {
            return (Integer) value;
        }
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            if (Double.isFinite(number) && number == Math.rint(number)) {
                return (int) number;
            }
        }
        return null;
    }

    private static void copyAppearanceField(JSONObject source, JSObject target, String key) {
        if (!source.has(key) || source.isNull(key)) {
            return;
        }
        Object value = source.opt(key);
        if (value instanceof String || value instanceof Boolean || value instanceof Integer || value instanceof Long || value instanceof Double) {
            target.put(key, value);
        }
    }

    private static String buildStubTranslation(String sourceText) {
        // Deterministic plain-text stub. Never include HTML markup.
        String sanitized = sourceText.replace('<', '(').replace('>', ')');
        String translated = "[EN stub] " + sanitized;
        if (translated.length() > MAX_TRANSLATION_CHARS) {
            return translated.substring(0, MAX_TRANSLATION_CHARS);
        }
        return translated;
    }

    @Override
    protected void handleOnDestroy() {
        destroyed.set(true);
        stubTranslationExecutor.shutdownNow();
        stubTranslationCancelled.clear();
        stubTranslationCompleted.clear();
        super.handleOnDestroy();
    }
}
