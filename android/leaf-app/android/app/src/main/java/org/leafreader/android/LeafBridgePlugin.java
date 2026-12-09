package org.leafreader.android;

import com.getcapacitor.Bridge;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.leafreader.android.core.bridge.BridgeRequestValidator;
import org.leafreader.android.core.model.AppSettingsRecord;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.store.LeafLibraryService;
import org.leafreader.android.storage.SqliteLeafStoreBackend;

@CapacitorPlugin(name = "LeafBridge")
public class LeafBridgePlugin extends Plugin {

    private final Object lock = new Object();
    private SqliteLeafStoreBackend store;
    private LeafLibraryService libraryService;

    @Override
    public void load() {
        synchronized (lock) {
            store = new SqliteLeafStoreBackend(getContext());
            libraryService = new LeafLibraryService(store);
            libraryService.reconcileRestoredRecords(System.currentTimeMillis());
        }
    }

    @Override
    protected void handleOnDestroy() {
        synchronized (lock) {
            SqliteLeafStoreBackend toClose = store;
            store = null;
            libraryService = null;
            if (toClose != null) {
                try {
                    toClose.close();
                } catch (RuntimeException ignored) {
                    // Never leak sensitive details to logs.
                }
            }
        }
        super.handleOnDestroy();
    }

    @PluginMethod
    public void getLaunchState(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        try {
            boolean hasSavedInstanceState = false;
            if (getActivity() instanceof MainActivity) {
                hasSavedInstanceState = ((MainActivity) getActivity()).hasSavedInstanceStateOnCreate();
            }
            int bookCount = safeBookCount();
            JSObject value = new JSObject();
            value.put("hasSavedInstanceState", hasSavedInstanceState);
            value.put("coldLaunchOpensLibrary", !hasSavedInstanceState);
            value.put("bookCount", bookCount);
            resolveOk(call, value);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void listLibrary(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        if (serviceOrUnavailable(call) == null) {
            return;
        }
        try {
            List<LibraryBookRecord> books;
            synchronized (lock) {
                books = store.listBooksOrderedByLastOpened();
            }
            JSArray arr = new JSArray();
            for (LibraryBookRecord book : books) {
                arr.put(bookToJson(book));
            }
            resolveOk(call, arr);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void getBookDetails(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "bookId" })) {
            return;
        }
        if (serviceOrUnavailable(call) == null) {
            return;
        }
        try {
            LibraryBookRecord book;
            synchronized (lock) {
                book = store.getBook(bookId);
            }
            if (book == null) {
                resolveError(call, SafeErrorCode.NOT_FOUND);
                return;
            }
            resolveOk(call, bookToJson(book));
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void openSession(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "bookId" })) {
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        try {
            BridgeResult<ReaderSession> result = service.openSession(bookId, System.currentTimeMillis());
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            ReaderSession session = result.value();
            LibraryBookRecord book;
            synchronized (lock) {
                book = store.getBook(bookId);
            }
            if (book == null) {
                service.closeSession(session.sessionId());
                resolveError(call, SafeErrorCode.NOT_FOUND);
                return;
            }
            Object locatorValue = locatorJsonToValue(book.locatorJson());
            if (locatorValue == INVALID_LOCATOR_SENTINEL) {
                service.closeSession(session.sessionId());
                resolveServiceUnavailable(call);
                return;
            }
            JSObject value = new JSObject();
            value.put("sessionId", session.sessionId());
            value.put("bookId", session.bookId());
            value.put("accessGeneration", session.accessGeneration());
            value.put("progress", book.progress());
            value.put("locator", locatorValue);
            resolveOk(call, value);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void closeSession(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String sessionId = requireUuidField(call, "sessionId");
        if (sessionId == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "sessionId" })) {
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        try {
            BridgeResult<Void> result = service.closeSession(sessionId);
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            JSObject value = new JSObject();
            value.put("sessionId", sessionId);
            value.put("closed", true);
            resolveOk(call, value);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void saveLocator(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String sessionId = requireUuidField(call, "sessionId");
        if (sessionId == null) {
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "sessionId", "bookId", "location", "progress" })) {
            return;
        }
        if (!call.getData().has("progress") || call.getData().isNull("progress")) {
            resolveInvalidRequest(call);
            return;
        }
        double progress;
        try {
            progress = call.getData().getDouble("progress");
        } catch (JSONException e) {
            resolveInvalidRequest(call);
            return;
        }
        if (!BridgeRequestValidator.validateProgress(progress)) {
            resolveInvalidRequest(call);
            return;
        }
        JSObject locationObj = call.getObject("location");
        if (locationObj == null) {
            resolveInvalidRequest(call);
            return;
        }
        String locatorJson = locationObj.toString();
        if (locatorJson == null || locatorJson.isBlank() || locatorJson.length() > 16_384) {
            resolveInvalidRequest(call);
            return;
        }
        if (BridgeRequestValidator.containsForbiddenTextKey(locatorJson)) {
            resolveInvalidRequest(call);
            return;
        }
        if (!isValidLocator(locationObj)) {
            resolveInvalidRequest(call);
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        try {
            BridgeResult<LibraryBookRecord> result = service.saveLocator(
                    sessionId,
                    bookId,
                    locatorJson,
                    progress,
                    System.currentTimeMillis());
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            LibraryBookRecord updated = result.value();
            JSObject value = new JSObject();
            value.put("saved", true);
            value.put("bookId", updated.bookId());
            value.put("accessGeneration", updated.accessGeneration());
            resolveOk(call, value);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void removeBook(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "bookId", "confirmed" })) {
            return;
        }
        if (!call.getData().has("confirmed") || call.getData().isNull("confirmed")) {
            resolveInvalidRequest(call);
            return;
        }
        boolean confirmed;
        try {
            Object raw = call.getData().get("confirmed");
            if (!(raw instanceof Boolean)) {
                resolveInvalidRequest(call);
                return;
            }
            confirmed = ((Boolean) raw).booleanValue();
        } catch (JSONException e) {
            resolveInvalidRequest(call);
            return;
        }
        if (!confirmed) {
            resolveInvalidRequest(call);
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        try {
            BridgeResult<Void> result = service.removeBook(bookId, true);
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            JSObject value = new JSObject();
            value.put("removed", true);
            value.put("bookId", bookId);
            resolveOk(call, value);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void getSettings(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        try {
            BridgeResult<AppSettingsRecord> result = service.getSettings();
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            resolveOk(call, settingsToJson(result.value(), call));
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void saveSettings(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "mode", "pageLayout", "appearance" })) {
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        BridgeResult<AppSettingsRecord> existingResult;
        try {
            existingResult = service.getSettings();
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
            return;
        }
        if (!existingResult.ok() || existingResult.value() == null) {
            resolveBridgeError(call, existingResult);
            return;
        }
        AppSettingsRecord existing = existingResult.value();
        String mode = existing.mode();
        String pageLayout = existing.pageLayout();
        if (call.getData().has("mode")) {
            if (call.getData().isNull("mode")) {
                resolveInvalidRequest(call);
                return;
            }
            String rawMode = call.getString("mode");
            if (!BridgeRequestValidator.validateMode(rawMode)) {
                resolveInvalidRequest(call);
                return;
            }
            mode = rawMode;
        }
        if (call.getData().has("pageLayout")) {
            if (call.getData().isNull("pageLayout")) {
                resolveInvalidRequest(call);
                return;
            }
            String rawLayout = call.getString("pageLayout");
            if (!BridgeRequestValidator.validatePageLayout(rawLayout)) {
                resolveInvalidRequest(call);
                return;
            }
            pageLayout = rawLayout;
        }
        String appearanceJson = existing.appearanceJson();
        if (call.getData().has("appearance")) {
            if (call.getData().isNull("appearance")) {
                resolveInvalidRequest(call);
                return;
            }
            JSObject appearance = call.getObject("appearance");
            if (appearance == null || !isValidAppearance(appearance)) {
                resolveInvalidRequest(call);
                return;
            }
            appearanceJson = appearance.toString();
            if (appearanceJson == null || appearanceJson.isBlank() || appearanceJson.length() > 16_384) {
                resolveInvalidRequest(call);
                return;
            }
            if (BridgeRequestValidator.containsForbiddenTextKey(appearanceJson)) {
                resolveInvalidRequest(call);
                return;
            }
        }
        try {
            BridgeResult<AppSettingsRecord> result = service.saveSettings(
                    mode,
                    pageLayout,
                    appearanceJson,
                    System.currentTimeMillis());
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            resolveOk(call, settingsToJson(result.value(), call));
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void listFonts(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        try {
            BridgeResult<List<FontRecord>> result = service.listFonts();
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            JSArray arr = new JSArray();
            for (FontRecord font : result.value()) {
                JSObject obj = new JSObject();
                obj.put("fontId", font.fontId());
                obj.put("familyName", font.familyName());
                obj.put("sourceKind", font.sourceKind());
                obj.put("installedAt", font.installedAtEpochMs());
                arr.put(obj);
            }
            resolveOk(call, arr);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void getGuardStats(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        long blockedNavigations = 0L;
        long blockedResources = 0L;
        long blockedDownloads = 0L;
        try {
            if (getBridge() != null && getBridge().getWebView() instanceof LeafBridgeWebView) {
                LeafBridgeWebView webView = (LeafBridgeWebView) getBridge().getWebView();
                LeafGuardedWebViewClient guard = webView.getGuardClient();
                if (guard != null) {
                    blockedNavigations = guard.getBlockedNavigations();
                    blockedResources = guard.getBlockedResources();
                }
                blockedDownloads = webView.getBlockedDownloads();
            }
            JSObject value = new JSObject();
            value.put("blockedNavigations", blockedNavigations);
            value.put("blockedResources", blockedResources);
            value.put("blockedDownloads", blockedDownloads);
            resolveOk(call, value);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    private boolean authorize(PluginCall call) {
        Bridge bridge = getBridge();
        if (bridge == null) {
            resolveUnauthorized(call);
            return false;
        }
        String serverUrl = bridge.getServerUrl();
        String origin = (serverUrl != null && !serverUrl.isEmpty()) ? serverUrl : bridge.getLocalUrl();
        if (!BridgeRequestValidator.isTrustedOrigin(origin)) {
            resolveUnauthorized(call);
            return false;
        }
        return true;
    }

    private LeafLibraryService serviceOrUnavailable(PluginCall call) {
        synchronized (lock) {
            if (libraryService == null || store == null) {
                resolveServiceUnavailable(call);
                return null;
            }
            return libraryService;
        }
    }

    private int safeBookCount() {
        synchronized (lock) {
            if (store == null) {
                return 0;
            }
            return store.listBooksOrderedByLastOpened().size();
        }
    }

    private boolean requireEmptyRequest(PluginCall call) {
        JSObject data = call.getData();
        if (data == null) {
            resolveInvalidRequest(call);
            return false;
        }
        if (data.length() != 0) {
            resolveInvalidRequest(call);
            return false;
        }
        return true;
    }

    private boolean rejectUnknownKeys(PluginCall call, String[] allowed) {
        JSObject data = call.getData();
        if (data == null) {
            resolveInvalidRequest(call);
            return false;
        }
        Iterator<String> keys = data.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean ok = false;
            for (int i = 0; i < allowed.length; i++) {
                if (allowed[i].equals(key)) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                resolveInvalidRequest(call);
                return false;
            }
            if (BridgeRequestValidator.containsForbiddenKeyName(key)) {
                resolveInvalidRequest(call);
                return false;
            }
        }
        return true;
    }

    private String requireUuidField(PluginCall call, String field) {
        JSObject data = call.getData();
        if (data == null || !data.has(field) || data.isNull(field)) {
            resolveInvalidRequest(call);
            return null;
        }
        String value = call.getString(field);
        if (!BridgeRequestValidator.isValidUuid(value)) {
            resolveInvalidRequest(call);
            return null;
        }
        return value;
    }

    private static JSObject bookToJson(LibraryBookRecord book) {
        JSObject obj = new JSObject();
        obj.put("id", book.bookId());
        obj.put("title", book.title());
        obj.put("author", book.author());
        obj.put("progress", book.progress());
        obj.put("missing", book.availability() != BookAvailability.READABLE);
        obj.put("availability", book.availability().name().toLowerCase(Locale.ROOT));
        obj.put("accessGeneration", book.accessGeneration());
        obj.put("hasCover", book.coverMime() != null || book.coverKey() != null);
        obj.put("lastOpenedAt", book.lastOpenedAtEpochMs());
        return obj;
    }

    private static JSObject settingsToJson(AppSettingsRecord record, PluginCall call) {
        JSObject out = new JSObject();
        out.put("mode", record.mode());
        out.put("pageLayout", record.pageLayout());
        String appearanceJson = record.appearanceJson();
        if (appearanceJson != null && !appearanceJson.isBlank()) {
            try {
                JSONObject parsed = new JSONObject(appearanceJson);
                out.put("appearance", JSObject.fromJSONObject(parsed));
            } catch (JSONException e) {
                // Omit invalid persisted appearance rather than leaking malformed data.
            }
        }
        return out;
    }

    private static final Object INVALID_LOCATOR_SENTINEL = new Object();

    private static Object locatorJsonToValue(String locatorJson) {
        if (locatorJson == null || locatorJson.isBlank()) {
            return JSONObject.NULL;
        }
        if (BridgeRequestValidator.containsForbiddenTextKey(locatorJson)) {
            return INVALID_LOCATOR_SENTINEL;
        }
        try {
            JSONObject parsed = new JSONObject(locatorJson);
            if (!isValidLocator(parsed)) {
                return INVALID_LOCATOR_SENTINEL;
            }
            return JSObject.fromJSONObject(parsed);
        } catch (JSONException e) {
            return INVALID_LOCATOR_SENTINEL;
        }
    }

    private static boolean isValidLocator(JSObject location) {
        try {
            return isValidLocator(locationToJSONObject(location));
        } catch (JSONException e) {
            return false;
        }
    }

    private static boolean isValidLocator(JSONObject location) throws JSONException {
        // Strict subset aligned to ReaderLocationSchema: href required, optional cfi/quote/quotePrefix/quoteSuffix/navId/navProgress/resourceProgress.
        String[] allowed = new String[] {
                "href", "cfi", "quote", "quotePrefix", "quoteSuffix", "navId", "navProgress", "resourceProgress"
        };
        Iterator<String> keys = location.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            boolean ok = false;
            for (int i = 0; i < allowed.length; i++) {
                if (allowed[i].equals(key)) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                return false;
            }
            if (BridgeRequestValidator.containsForbiddenKeyName(key)) {
                return false;
            }
        }
        if (!location.has("href") || location.isNull("href")) {
            return false;
        }
        Object hrefObj = location.get("href");
        if (!(hrefObj instanceof String)) {
            return false;
        }
        String href = (String) hrefObj;
        if (href.length() < 1 || href.length() > 240) {
            return false;
        }
        if (!validateOptionalBoundedString(location, "cfi", 4000)) {
            return false;
        }
        if (!validateOptionalBoundedString(location, "quote", 1000)) {
            return false;
        }
        if (!validateOptionalBoundedString(location, "quotePrefix", 200)) {
            return false;
        }
        if (!validateOptionalBoundedString(location, "quoteSuffix", 200)) {
            return false;
        }
        if (!validateOptionalBoundedString(location, "navId", 200)) {
            return false;
        }
        if (!validateOptionalProgress(location, "navProgress")) {
            return false;
        }
        if (!validateOptionalProgress(location, "resourceProgress")) {
            return false;
        }
        return true;
    }

    private static boolean isValidAppearance(JSObject appearance) {
        try {
            JSONObject obj = appearanceToJSONObject(appearance);
            String[] allowed = new String[] {
                    "theme", "backgroundColor", "fontColor", "fontSize", "margin", "lineHeight", "paragraphSpacing", "fontFamily"
            };
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                boolean ok = false;
                for (int i = 0; i < allowed.length; i++) {
                    if (allowed[i].equals(key)) {
                        ok = true;
                        break;
                    }
                }
                if (!ok) {
                    return false;
                }
            }
            if (!obj.has("theme") || obj.isNull("theme")) {
                return false;
            }
            Object themeObj = obj.get("theme");
            if (!(themeObj instanceof String)) {
                return false;
            }
            String theme = (String) themeObj;
            if (!("system".equals(theme) || "light".equals(theme) || "dark".equals(theme)
                    || "sepia".equals(theme) || "custom".equals(theme))) {
                return false;
            }
            if ("custom".equals(theme)) {
                if (!obj.has("backgroundColor") || obj.isNull("backgroundColor")) {
                    return false;
                }
            }
            if (obj.has("backgroundColor")) {
                if (obj.isNull("backgroundColor") || !isValidHexColor(obj.opt("backgroundColor"))) {
                    return false;
                }
            }
            if (obj.has("fontColor")) {
                if (obj.isNull("fontColor") || !isValidHexColor(obj.opt("fontColor"))) {
                    return false;
                }
            }
            if (!obj.has("fontSize") || obj.isNull("fontSize") || !isNumberInRange(obj.opt("fontSize"), 12.0, 36.0)) {
                return false;
            }
            if (!obj.has("margin") || obj.isNull("margin") || !isNumberInRange(obj.opt("margin"), 16.0, 120.0)) {
                return false;
            }
            if (!obj.has("lineHeight") || obj.isNull("lineHeight") || !isNumberInRange(obj.opt("lineHeight"), 1.1, 2.5)) {
                return false;
            }
            if (!obj.has("paragraphSpacing") || obj.isNull("paragraphSpacing") || !isNumberInRange(obj.opt("paragraphSpacing"), 0.0, 4.0)) {
                return false;
            }
            if (!obj.has("fontFamily") || obj.isNull("fontFamily")) {
                return false;
            }
            Object fontFamilyObj = obj.get("fontFamily");
            if (!(fontFamilyObj instanceof String)) {
                return false;
            }
            String fontFamily = (String) fontFamilyObj;
            if (fontFamily.length() < 1 || fontFamily.length() > 100) {
                return false;
            }
            if (!fontFamily.matches("^[A-Za-z0-9 ]+$")) {
                return false;
            }
            return true;
        } catch (JSONException e) {
            return false;
        }
    }

    private static JSONObject locationToJSONObject(JSObject obj) throws JSONException {
        return new JSONObject(obj.toString());
    }

    private static JSONObject appearanceToJSONObject(JSObject obj) throws JSONException {
        return new JSONObject(obj.toString());
    }

    private static boolean isValidHexColor(Object value) {
        if (!(value instanceof String)) {
            return false;
        }
        String s = (String) value;
        return s.matches("^#[0-9a-fA-F]{6}$");
    }

    private static boolean isNumberInRange(Object value, double min, double max) {
        if (!(value instanceof Number)) {
            return false;
        }
        double d = ((Number) value).doubleValue();
        if (Double.isNaN(d) || Double.isInfinite(d)) {
            return false;
        }
        return d >= min && d <= max;
    }

    private static boolean validateOptionalBoundedString(JSONObject obj, String key, int max) throws JSONException {
        if (!obj.has(key)) {
            return true;
        }
        if (obj.isNull(key)) {
            return false;
        }
        Object value = obj.get(key);
        if (!(value instanceof String)) {
            return false;
        }
        String s = (String) value;
        return s.length() <= max;
    }

    private static boolean validateOptionalProgress(JSONObject obj, String key) throws JSONException {
        if (!obj.has(key)) {
            return true;
        }
        if (obj.isNull(key)) {
            return false;
        }
        Object value = obj.get(key);
        if (!(value instanceof Number)) {
            return false;
        }
        double d = ((Number) value).doubleValue();
        return !Double.isNaN(d) && !Double.isInfinite(d) && d >= 0.0 && d <= 1.0;
    }

    private static void resolveOk(PluginCall call, Object value) {
        JSObject out = new JSObject();
        out.put("ok", true);
        out.put("value", value);
        call.resolve(out);
    }

    private static void resolveError(PluginCall call, SafeErrorCode code) {
        JSObject err = new JSObject();
        err.put("code", code.name());
        err.put("correlationId", UUID.randomUUID().toString());
        JSObject out = new JSObject();
        out.put("ok", false);
        out.put("error", err);
        call.resolve(out);
    }

    private static void resolveBridgeError(PluginCall call, BridgeResult<?> result) {
        JSObject err = new JSObject();
        err.put("code", result.errorCode().name());
        err.put("correlationId", result.correlationId());
        JSObject out = new JSObject();
        out.put("ok", false);
        out.put("error", err);
        call.resolve(out);
    }

    private static void resolveInvalidRequest(PluginCall call) {
        resolveError(call, SafeErrorCode.INVALID_REQUEST);
    }

    private static void resolveUnauthorized(PluginCall call) {
        resolveError(call, SafeErrorCode.UNAUTHORIZED);
    }

    private static void resolveServiceUnavailable(PluginCall call) {
        resolveError(call, SafeErrorCode.SERVICE_UNAVAILABLE);
    }
}