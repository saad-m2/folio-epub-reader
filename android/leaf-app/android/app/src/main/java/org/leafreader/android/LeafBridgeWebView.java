package org.leafreader.android;

import android.content.Context;
import android.content.res.Resources;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.webkit.WebViewClient;
import com.getcapacitor.CapacitorWebView;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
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
    private volatile boolean readerSelectionMenuSuppressed;

    public LeafBridgeWebView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    void setReaderSelectionMenuSuppressed(boolean suppressed) {
        readerSelectionMenuSuppressed = suppressed;
    }

    boolean shouldSuppressSelectionMenu(Menu menu) {
        return readerSelectionMenuSuppressed && menu != null && !hasEditableMenuItem(menu);
    }

    private boolean hasEditableMenuItem(Menu menu) {
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (item == null) {
                continue;
            }
            int id = item.getItemId();
            if (id == android.R.id.cut
                    || id == android.R.id.paste
                    || id == android.R.id.pasteAsPlainText
                    || id == android.R.id.autofill
                    || id == android.R.id.undo
                    || id == android.R.id.redo) {
                return true;
            }
            if (id != 0) {
                try {
                    String entry = getResources().getResourceEntryName(id);
                    if (entry != null) {
                        String lower = entry.toLowerCase(Locale.ROOT);
                        if (lower.contains("paste") || lower.contains("cut") || lower.contains("autofill")) {
                            return true;
                        }
                    }
                } catch (Resources.NotFoundException ignored) {
                    // WebView-package or dynamic menu item IDs are checked by title below.
                }
            }
            CharSequence title = item.getTitle();
            if (title != null) {
                String lowerTitle = title.toString().toLowerCase(Locale.ROOT);
                if ("paste".equals(lowerTitle)
                        || "cut".equals(lowerTitle)
                        || "paste as plain text".equals(lowerTitle)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public ActionMode startActionMode(ActionMode.Callback callback) {
        if (callback == null) {
            return super.startActionMode(null);
        }
        return super.startActionMode(wrapActionModeCallback(callback));
    }

    @Override
    public ActionMode startActionMode(ActionMode.Callback callback, int type) {
        if (callback == null) {
            return super.startActionMode(null, type);
        }
        return super.startActionMode(wrapActionModeCallback(callback), type);
    }

    private ActionMode.Callback wrapActionModeCallback(final ActionMode.Callback delegate) {
        return new ActionMode.Callback2() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                boolean created = delegate.onCreateActionMode(mode, menu);
                if (created && shouldSuppressSelectionMenu(menu)) {
                    menu.clear();
                }
                return created;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                boolean prepared = delegate.onPrepareActionMode(mode, menu);
                if (shouldSuppressSelectionMenu(menu)) {
                    boolean hadItems = menu.size() > 0;
                    menu.clear();
                    return prepared || hadItems;
                }
                return prepared;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return delegate.onActionItemClicked(mode, item);
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                delegate.onDestroyActionMode(mode);
            }

            @Override
            public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                if (delegate instanceof ActionMode.Callback2) {
                    ((ActionMode.Callback2) delegate).onGetContentRect(mode, view, outRect);
                } else {
                    super.onGetContentRect(mode, view, outRect);
                }
            }
        };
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