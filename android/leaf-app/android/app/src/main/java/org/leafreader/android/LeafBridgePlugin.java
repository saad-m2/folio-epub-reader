package org.leafreader.android;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.Bridge;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;
import org.leafreader.android.core.bridge.BridgeRequestValidator;
import org.leafreader.android.core.epub.BoundedInputSupplier;
import org.leafreader.android.core.epub.EpubBudgetLimits;
import org.leafreader.android.core.epub.EpubValidationResult;
import org.leafreader.android.core.epub.GuardedEpubValidator;
import org.leafreader.android.core.epub.HeaderImageBoundsProber;
import org.leafreader.android.core.epub.ImageBoundsProber;
import org.leafreader.android.core.epub.ValidatedEpub;
import org.leafreader.android.core.importflow.CoverPersistCallback;
import org.leafreader.android.core.importflow.ImportCoordinator;
import org.leafreader.android.core.importflow.ImportEntryPoint;
import org.leafreader.android.core.importflow.ImportEvaluationOutcome;
import org.leafreader.android.core.model.AppSettingsRecord;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.fonts.FontCatalogManager;
import org.leafreader.android.core.fonts.FontDataPayload;
import org.leafreader.android.core.fonts.FontStatusItem;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.model.UriBindingRecord;
import org.leafreader.android.core.revalidation.PreOpenOutcome;
import org.leafreader.android.core.revalidation.RevalidationSummary;
import org.leafreader.android.core.revalidation.SourceAccessClassifier;
import org.leafreader.android.core.revalidation.SourceProbeAdapter;
import org.leafreader.android.core.revalidation.SourceProbeSignal;
import org.leafreader.android.core.revalidation.SourceRevalidationCoordinator;
import org.leafreader.android.core.revalidation.ValidatedEpubSupplier;
import org.leafreader.android.core.store.LeafLibraryService;
import org.leafreader.android.peer.AndroidPeerBookTransferHost;
import org.leafreader.android.peer.AndroidPeerBridgeFacade;
import org.leafreader.android.peer.AndroidPeerClient;
import org.leafreader.android.peer.LocalBookStreamInfo;
import org.leafreader.android.peer.LocalCatalogBookInfo;
import org.leafreader.android.peer.ReceivedBookImportOutcome;
import org.leafreader.android.storage.AndroidCoverStore;
import org.leafreader.android.storage.AndroidFontHttpsDownloader;
import org.leafreader.android.storage.AndroidFontStore;
import org.leafreader.android.storage.SqliteLeafStoreBackend;
import org.leafreader.android.update.AndroidAppUpdater;

@CapacitorPlugin(name = "LeafBridge")
public class LeafBridgePlugin extends Plugin {

    private static final String ACTION_PICK_BOOKS = "pickBooksResult";
    private static final String ACTION_RECOVER_TEMP_GRANT = "recoverTemporaryGrantResult";
    private static final String ACTION_RELINK_BOOK = "relinkBookResult";
    private static final String ACTION_PICK_RECEIVED_BOOKS_DIR = "pickReceivedBooksDirResult";
    private static final String RECEIVED_URI_PREFIX = "leaf-received://";
    private static final String RECEIVED_AUTHORITY = "leaf.received";
    private static final int MAX_ARCHIVE_CHUNK_BYTES = 512 * 1024;
    private static final int MAX_CACHED_SESSION_FILES = 2;

    private static final class CachedSessionFile {
        final String sessionId;
        final String bookId;
        final int accessGeneration;
        final String documentUri;
        final ParcelFileDescriptor pfd;
        final long totalBytes;

        CachedSessionFile(
                String sessionId,
                String bookId,
                int accessGeneration,
                String documentUri,
                ParcelFileDescriptor pfd,
                long totalBytes) {
            this.sessionId = sessionId;
            this.bookId = bookId;
            this.accessGeneration = accessGeneration;
            this.documentUri = documentUri;
            this.pfd = pfd;
            this.totalBytes = totalBytes;
        }
    }

    private final Object archiveCacheLock = new Object();
    private final LinkedHashMap<String, CachedSessionFile> cachedSessionFiles =
            new LinkedHashMap<String, CachedSessionFile>(MAX_CACHED_SESSION_FILES, 0.75f, true);

    private final Object lock = new Object();
    private SqliteLeafStoreBackend store;
    private LeafLibraryService libraryService;
    private ImportCoordinator importCoordinator;
    private SourceRevalidationCoordinator revalidationCoordinator;
    private AndroidCoverStore coverStore;
    private FontCatalogManager fontCatalogManager;
    private ExecutorService ioExecutor;
    private AndroidTranslationBridge translation;
    private AndroidPeerClient peerClient;
    private AndroidPeerBridgeFacade peerFacade;
    private AndroidAppUpdater appUpdater;

    @Override
    public void load() {
        synchronized (lock) {
            store = new SqliteLeafStoreBackend(getContext());
            libraryService = new LeafLibraryService(store);
            coverStore = new AndroidCoverStore(getContext(), EpubBudgetLimits.DEFAULT_MAX_COVER_BYTES);
            fontCatalogManager = new FontCatalogManager(libraryService, new AndroidFontStore(getContext()), new AndroidFontHttpsDownloader());
            importCoordinator = new ImportCoordinator(libraryService, store);
            revalidationCoordinator = new SourceRevalidationCoordinator(libraryService, store, importCoordinator, new SourceAccessClassifier());
            ioExecutor = Executors.newSingleThreadExecutor();
            libraryService.reconcileRestoredRecords(System.currentTimeMillis());
            LeafLibraryService sessionOwner = libraryService;
            translation = new AndroidTranslationBridge(
                    getContext(),
                    id -> sessionOwner.getActiveSession(id).ok(),
                    (sessionId, requestId, delta) -> {
                        JSObject data = new JSObject();
                        data.put("sessionId", sessionId);
                        data.put("requestId", requestId);
                        data.put("delta", delta);
                        notifyListeners("remoteTranslationDelta", data, false);
                        return kotlin.Unit.INSTANCE;
                    });
            peerClient = new AndroidPeerClient(
                    getContext(),
                    libraryService,
                    fontCatalogManager,
                    translation,
                    new AndroidBookTransferHostImpl());
            translation.attachPeerClient(peerClient);
            peerFacade = new AndroidPeerBridgeFacade(peerClient);
            appUpdater = new AndroidAppUpdater(getContext());
        }
    }

    @Override
    protected void handleOnResume() {
        translation.resume();
        if (peerClient != null) {
            peerClient.onResume();
        }
        if (appUpdater != null) {
            appUpdater.onResume();
        }
        super.handleOnResume();
    }

    @Override
    protected void handleOnPause() {
        translation.pause();
        if (peerClient != null) {
            peerClient.onPause();
        }
        super.handleOnPause();
    }

    @Override
    protected void handleOnDestroy() {
        setReaderSelectionMenuSuppressed(false);
        translation.destroy();
        if (peerClient != null) {
            peerClient.onDestroy();
        }
        if (appUpdater != null) {
            appUpdater.destroy();
        }
        ExecutorService executorToShutdown = null;
        closeAllCachedSessionFiles();
        synchronized (lock) {
            executorToShutdown = ioExecutor;
            ioExecutor = null;
            revalidationCoordinator = null;
            importCoordinator = null;
            fontCatalogManager = null;
            coverStore = null;
            libraryService = null;
            SqliteLeafStoreBackend toClose = store;
            store = null;
            if (toClose != null) {
                try {
                    toClose.close();
                } catch (RuntimeException ignored) {
                    // Never leak sensitive details to logs.
                }
            }
        }
        if (executorToShutdown != null) {
            executorToShutdown.shutdown();
            try {
                if (!executorToShutdown.awaitTermination(2, TimeUnit.SECONDS)) {
                    executorToShutdown.shutdownNow();
                }
            } catch (InterruptedException e) {
                executorToShutdown.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        super.handleOnDestroy();
    }

    private void setReaderSelectionMenuSuppressed(boolean suppressed) {
        if (getBridge() != null && getBridge().getWebView() instanceof LeafBridgeWebView) {
            ((LeafBridgeWebView) getBridge().getWebView()).setReaderSelectionMenuSuppressed(suppressed);
        }
    }

    @PluginMethod
    public void getAppUpdateStatus(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        resolveOk(call, appUpdater.getStatus());
    }

    @PluginMethod
    public void checkAppUpdates(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        resolveOk(call, appUpdater.checkAndDownload());
    }

    @PluginMethod
    public void installAppUpdate(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        resolveOk(call, appUpdater.installUpdate(getActivity()));
    }

    @PluginMethod
    public void listTranslationProviders(PluginCall call) {
        if (authorize(call) && requireEmptyRequest(call)) translation.list(call);
    }

    @PluginMethod
    public void saveTranslationAccount(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "provider", "primary", "secondary" })) return;
        String provider = translationProvider(call);
        if (provider == null) return;
        Object primary = call.getData().remove("primary");
        Object secondary = call.getData().remove("secondary");
        if (!(primary instanceof String) || ((String) primary).length() > 512
                || (secondary != null && (!(secondary instanceof String) || ((String) secondary).length() > 512))) {
            resolveInvalidRequest(call);
            return;
        }
        translation.save(call, provider, (String) primary, (String) secondary);
    }

    @PluginMethod
    public void removeTranslationAccount(PluginCall call) {
        String provider = translationProviderRequest(call);
        if (provider != null) translation.remove(call, provider);
    }

    @PluginMethod
    public void chooseTranslationProvider(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "provider" })) return;
        Object candidate = call.getData().opt("provider");
        if (candidate instanceof String && switch ((String) candidate) {
            case "microsoft", "zpk", "lara", "traduck", "deepl", "remote_ollama" -> true;
            default -> false;
        }) {
            translation.choose(call, (String) candidate);
            return;
        }
        resolveInvalidRequest(call);
    }

    @PluginMethod
    public void loadRemoteOllama(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        translation.loadRemoteOllama(call);
    }

    @PluginMethod
    public void unloadRemoteOllama(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        translation.unloadRemoteOllama(call);
    }

    @PluginMethod
    public void getPeerStatus(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        resolveOk(call, peerFacade.getStatusJson());
    }

    @PluginMethod
    public void updatePeerSettings(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] {
                "librarySyncEnabled", "credentialSyncEnabled", "customRelayUrl", "deviceName" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        Boolean libSync = call.getData().has("librarySyncEnabled") ? call.getBoolean("librarySyncEnabled") : null;
        Boolean credSync = call.getData().has("credentialSyncEnabled") ? call.getBoolean("credentialSyncEnabled") : null;
        boolean hasRelay = call.getData().has("customRelayUrl");
        boolean clearRelay = hasRelay && (call.getData().isNull("customRelayUrl") || call.getString("customRelayUrl", "").isBlank());
        String customRelay = (hasRelay && !clearRelay) ? call.getString("customRelayUrl") : null;
        String deviceName = call.getData().has("deviceName") && !call.getData().isNull("deviceName")
                ? call.getString("deviceName") : null;
        peerFacade.updateSettings(call, libSync, credSync, customRelay, clearRelay, deviceName);
    }

    @PluginMethod
    public void startPeerPairing(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "ticket" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String ticket = call.getString("ticket");
        if (ticket == null || ticket.isBlank() || ticket.length() > 420) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.startPairing(call, ticket);
    }

    @PluginMethod
    public void confirmPeerPairing(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "accepted" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        Boolean accepted = call.getBoolean("accepted");
        if (accepted == null) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.confirmPairing(call, accepted.booleanValue());
    }

    @PluginMethod
    public void cancelPeerPairing(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        peerFacade.cancelPairing(call);
    }

    @PluginMethod
    public void startPeerHostingPairing(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        peerFacade.startHostingPairing(call);
    }

    @PluginMethod
    public void getPeerBookCatalog(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "endpointId" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String endpointId = call.getString("endpointId");
        if (endpointId == null || !endpointId.matches("^[0-9a-f]{64}$")) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.getPeerBookCatalog(call, endpointId);
    }

    @PluginMethod
    public void refreshPeerBookCatalog(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "endpointId" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String endpointId = call.getString("endpointId");
        if (endpointId == null || !endpointId.matches("^[0-9a-f]{64}$")) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.refreshPeerBookCatalog(call, endpointId);
    }

    @PluginMethod
    public void requestPeerBook(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "endpointId", "contentHash" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String endpointId = call.getString("endpointId");
        String contentHash = call.getString("contentHash");
        if (endpointId == null || !endpointId.matches("^[0-9a-f]{64}$")
                || contentHash == null || !contentHash.matches("^[0-9a-f]{64}$")) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.requestPeerBook(call, endpointId, contentHash);
    }

    @PluginMethod
    public void chooseReceivedBooksDir(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            Uri initialUri = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:Books");
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
        } catch (RuntimeException ignored) {
            // Optional initial folder hint
        }
        startActivityForResult(call, intent, ACTION_PICK_RECEIVED_BOOKS_DIR);
    }

    @ActivityCallback
    private void pickReceivedBooksDirResult(PluginCall call, ActivityResult result) {
        if (call == null || !authorize(call)) {
            return;
        }
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        if (result == null || result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) {
            JSObject out = new JSObject();
            out.put("cancelled", true);
            out.put("status", peerFacade.getStatusJson());
            resolveOk(call, out);
            return;
        }
        Uri treeUri = result.getData().getData();
        if (treeUri == null || !"content".equalsIgnoreCase(treeUri.getScheme())) {
            resolveInvalidRequest(call);
            return;
        }
        try {
            getContext().getContentResolver().takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException e) {
            resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
            return;
        }
        String label = formatTreeUriLabel(treeUri);
        JSObject updatedStatus = peerFacade.setReceivedBooksFolderJson(treeUri.toString(), label);
        JSObject out = new JSObject();
        out.put("cancelled", false);
        out.put("status", updatedStatus);
        resolveOk(call, out);
    }

    @PluginMethod
    public void clearReceivedBooksDir(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        peerFacade.clearReceivedBooksFolder(call);
    }

    @PluginMethod
    public void unpairPeer(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "endpointId" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String endpointId = call.getString("endpointId");
        if (endpointId == null || !endpointId.matches("^[0-9a-f]{64}$")) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.unpairPeer(call, endpointId);
    }

    @PluginMethod
    public void resetPeerIdentity(PluginCall call) {
        if (!authorize(call) || !requireEmptyRequest(call)) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        peerFacade.resetIdentity(call);
    }

    @PluginMethod
    public void queryPeerLiveStatus(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "endpointId" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String endpointId = call.getString("endpointId");
        if (endpointId != null && !endpointId.matches("^[0-9a-f]{64}$")) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.queryLiveStatus(call, endpointId);
    }

    @PluginMethod
    public void syncPeerNow(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "endpointId", "allowClockSkewOverride" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String endpointId = call.getString("endpointId");
        if (endpointId != null && !endpointId.matches("^[0-9a-f]{64}$")) {
            resolveInvalidRequest(call);
            return;
        }
        boolean allowOverride = Boolean.TRUE.equals(call.getBoolean("allowClockSkewOverride", false));
        peerFacade.syncNow(call, endpointId, allowOverride);
    }

    @PluginMethod
    public void resolvePeerFreshImport(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "bookId", "applyRemote" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) return;
        Boolean applyRemote = call.getBoolean("applyRemote");
        if (applyRemote == null) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.resolveFreshImport(call, bookId, applyRemote.booleanValue());
    }

    @PluginMethod
    public void resolvePeerLegacyConflict(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "bookId", "choice" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) return;
        String choice = call.getString("choice");
        if (!"local".equals(choice) && !"remote".equals(choice)) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.resolveLegacyConflict(call, bookId, choice);
    }

    @PluginMethod
    public void resolvePeerEditionCandidate(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "bookId", "apply" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) return;
        Boolean apply = call.getBoolean("apply");
        if (apply == null) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.resolveEditionCandidate(call, bookId, apply.booleanValue());
    }

    @PluginMethod
    public void resolvePeerActiveSessionUpdate(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "bookId", "jumpToRemote" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String bookId = requireUuidField(call, "bookId");
        if (bookId == null) return;
        Boolean jumpToRemote = call.getBoolean("jumpToRemote");
        if (jumpToRemote == null) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.resolveActiveSessionUpdate(call, bookId, jumpToRemote.booleanValue());
    }

    @PluginMethod
    public void getAnkiStatus(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "endpointId" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String endpointId = call.getString("endpointId");
        if (endpointId != null && !endpointId.matches("^[0-9a-f]{64}$")) {
            resolveInvalidRequest(call);
            return;
        }
        peerFacade.getAnkiStatus(call, endpointId);
    }

    @PluginMethod
    public void submitAnkiWord(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "word", "context", "notes", "deckId", "requestId" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String word = call.getString("word");
        if (word == null || word.trim().isEmpty() || word.length() > 300) {
            resolveInvalidRequest(call);
            return;
        }
        String context = call.getString("context");
        if (context != null && context.length() > 6000) {
            resolveInvalidRequest(call);
            return;
        }
        String notes = call.getString("notes");
        if (notes != null && notes.length() > 2000) {
            resolveInvalidRequest(call);
            return;
        }
        String deckId = call.getString("deckId");
        if (deckId != null && !deckId.isEmpty() && (deckId.length() > 100 || !deckId.matches("^[a-z0-9][a-z0-9_-]*$"))) {
            resolveInvalidRequest(call);
            return;
        }
        String requestId = call.getString("requestId");
        if (requestId != null && !requestId.isEmpty()) {
            try {
                UUID.fromString(requestId);
            } catch (IllegalArgumentException e) {
                resolveInvalidRequest(call);
                return;
            }
        }
        peerFacade.submitAnkiWord(call, word, context, notes, deckId, requestId);
    }

    @PluginMethod
    public void retryAnkiJob(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "jobId" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String jobId = requireUuidField(call, "jobId");
        if (jobId == null) return;
        peerFacade.retryAnkiJob(call, jobId);
    }

    @PluginMethod
    public void deletePendingAnkiWord(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "id" })) return;
        if (peerFacade == null) {
            resolveServiceUnavailable(call);
            return;
        }
        String id = requireUuidField(call, "id");
        if (id == null) return;
        peerFacade.deletePendingAnkiWord(call, id);
    }

    @PluginMethod
    public void checkTranslationProvider(PluginCall call) {
        String provider = translationProviderRequest(call);
        if (provider != null) translation.check(call, provider);
    }

    @PluginMethod
    public void translateSelection(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "sessionId", "requestId", "text" })) return;
        String sessionId = requireUuidField(call, "sessionId");
        if (sessionId == null) return;
        String requestId = requireUuidField(call, "requestId");
        if (requestId == null) return;
        Object text = call.getData().remove("text");
        if (!(text instanceof String) || ((String) text).length() > 5000 || ((String) text).isBlank()) {
            resolveInvalidRequest(call);
            return;
        }
        translation.translate(call, sessionId, requestId, (String) text);
    }

    @PluginMethod
    public void cancelTranslation(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "sessionId", "requestId" })) return;
        String sessionId = requireUuidField(call, "sessionId");
        if (sessionId == null) return;
        String requestId = requireUuidField(call, "requestId");
        if (requestId != null) translation.cancel(call, sessionId, requestId);
    }

    @PluginMethod
    public void copyTranslation(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "sessionId", "requestId" })) return;
        String sessionId = requireUuidField(call, "sessionId");
        if (sessionId == null) return;
        String requestId = requireUuidField(call, "requestId");
        if (requestId != null) translation.copy(call, sessionId, requestId);
    }

    @PluginMethod
    public void copySelection(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "sessionId", "text" })) return;
        String sessionId = requireUuidField(call, "sessionId");
        if (sessionId == null) return;
        Object text = call.getData().remove("text");
        if (!(text instanceof String) || ((String) text).length() > 5000 || ((String) text).isBlank()) {
            resolveInvalidRequest(call);
            return;
        }
        translation.copySelection(call, sessionId, (String) text);
    }

    private String translationProviderRequest(PluginCall call) {
        if (!authorize(call) || !rejectUnknownKeys(call, new String[] { "provider" })) return null;
        return translationProvider(call);
    }

    private static String translationProvider(PluginCall call) {
        Object candidate = call.getData().opt("provider");
        if (candidate instanceof String && switch ((String) candidate) {
            case "microsoft", "zpk", "lara", "traduck", "deepl" -> true;
            default -> false;
        }) return (String) candidate;
        resolveInvalidRequest(call);
        return null;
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
            setReaderSelectionMenuSuppressed(true);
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
            closeCachedSessionFile(sessionId);
            translation.closeSession(sessionId);
            setReaderSelectionMenuSuppressed(false);
            JSObject value = new JSObject();
            value.put("sessionId", sessionId);
            value.put("closed", true);
            resolveOk(call, value);
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    @PluginMethod
    public void readSessionArchiveChunk(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String sessionId = requireUuidField(call, "sessionId");
        if (sessionId == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "sessionId", "offset", "maxBytes" })) {
            return;
        }
        final long offset;
        final int maxBytes;
        try {
            offset = requireIntegralLongField(call, "offset");
            maxBytes = requireIntegralIntField(call, "maxBytes");
        } catch (IllegalArgumentException e) {
            resolveInvalidRequest(call);
            return;
        }
        if (offset < 0L || offset > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
            resolveInvalidRequest(call);
            return;
        }
        if (maxBytes < 1 || maxBytes > MAX_ARCHIVE_CHUNK_BYTES) {
            resolveInvalidRequest(call);
            return;
        }

        final LeafLibraryService service = serviceOrUnavailable(call);
        if (service == null) {
            return;
        }
        executeIo(call, () -> {
            BridgeResult<ReaderSession> active = service.getActiveSession(sessionId);
            if (!active.ok()) {
                closeCachedSessionFile(sessionId);
                resolveBridgeError(call, active);
                return;
            }
            ReaderSession session = active.value();
            final UriBindingRecord binding;
            final LibraryBookRecord book;
            synchronized (lock) {
                binding = store == null ? null : store.getUriBinding(session.bookId());
                book = store == null ? null : store.getBook(session.bookId());
            }
            if (binding == null || book == null || binding.documentUri() == null) {
                closeCachedSessionFile(sessionId);
                resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
                return;
            }
            final File receivedFile = resolveReceivedBookFile(binding.documentUri());
            final Uri uri;
            if (receivedFile == null) {
                try {
                    uri = Uri.parse(binding.documentUri());
                } catch (RuntimeException e) {
                    closeCachedSessionFile(sessionId);
                    resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
                    return;
                }
                if (!"content".equalsIgnoreCase(uri.getScheme())) {
                    closeCachedSessionFile(sessionId);
                    resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
                    return;
                }
            } else {
                uri = null;
            }

            CachedSessionFile cached = getCachedSessionFile(sessionId, session.accessGeneration(), binding.documentUri());
            ParcelFileDescriptor pfd = cached == null ? null : cached.pfd;
            boolean openedHere = false;
            try {
                if (pfd == null) {
                    if (receivedFile != null) {
                        pfd = ParcelFileDescriptor.open(receivedFile, ParcelFileDescriptor.MODE_READ_ONLY);
                    } else {
                        pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
                    }
                    openedHere = true;
                }
                if (pfd == null) {
                    closeCachedSessionFile(sessionId);
                    resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
                    return;
                }

                long statSize = pfd.getStatSize();
                if (statSize > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                    closeCachedSessionFile(sessionId);
                    if (openedHere) {
                        closeQuietly(pfd);
                    }
                    resolveError(call, SafeErrorCode.QUOTA_EXCEEDED);
                    return;
                }

                if (statSize >= 0L) {
                    if (offset >= statSize) {
                        closeCachedSessionFile(sessionId);
                        if (openedHere) {
                            closeQuietly(pfd);
                        }
                        JSObject value = new JSObject();
                        value.put("sessionId", sessionId);
                        value.put("offset", offset);
                        value.put("totalBytes", statSize);
                        value.put("eof", true);
                        value.put("dataBase64", "");
                        resolveOk(call, value);
                        return;
                    }

                    int toRead = (int) Math.min((long) maxBytes, statSize - offset);
                    byte[] buffer = new byte[toRead];
                    int totalRead = 0;
                    boolean shortEof = false;
                    while (totalRead < toRead) {
                        try {
                            int read = Os.pread(pfd.getFileDescriptor(), buffer, totalRead, toRead - totalRead, offset + totalRead);
                            if (read <= 0) {
                                shortEof = true;
                                break;
                            }
                            totalRead += read;
                        } catch (ErrnoException e) {
                            if (e.errno == OsConstants.EINTR) {
                                continue;
                            }
                            throw e;
                        }
                    }
                    long reportedTotal = shortEof ? (offset + (long) totalRead) : statSize;
                    boolean eof = shortEof || totalRead == 0 || ((offset + (long) totalRead) >= reportedTotal);
                    byte[] payload = totalRead == buffer.length ? buffer : Arrays.copyOf(buffer, totalRead);
                    if (eof) {
                        closeCachedSessionFile(sessionId);
                        if (openedHere) {
                            closeQuietly(pfd);
                        }
                    } else if (openedHere) {
                        cacheSessionFile(sessionId, new CachedSessionFile(
                                sessionId,
                                session.bookId(),
                                session.accessGeneration(),
                                binding.documentUri(),
                                pfd,
                                reportedTotal));
                    }
                    JSObject value = new JSObject();
                    value.put("sessionId", sessionId);
                    value.put("offset", offset);
                    value.put("totalBytes", reportedTotal);
                    value.put("eof", eof);
                    value.put("dataBase64", Base64.encodeToString(payload, Base64.NO_WRAP));
                    resolveOk(call, value);
                    return;
                }

                // Unknown size or non-seekable stat: fall back to stream.
                closeCachedSessionFile(sessionId);
                if (openedHere) {
                    closeQuietly(pfd);
                }
                readChunkByInputStream(call, sessionId, book, uri, offset, maxBytes);
            } catch (ErrnoException e) {
                closeCachedSessionFile(sessionId);
                if (openedHere) {
                    closeQuietly(pfd);
                }
                readChunkByInputStreamSafe(call, sessionId, book, uri, offset, maxBytes);
            } catch (InterruptedIOException e) {
                closeCachedSessionFile(sessionId);
                if (openedHere) {
                    closeQuietly(pfd);
                }
                readChunkByInputStreamSafe(call, sessionId, book, uri, offset, maxBytes);
            } catch (SecurityException e) {
                closeCachedSessionFile(sessionId);
                if (openedHere) {
                    closeQuietly(pfd);
                }
                resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
            } catch (FileNotFoundException e) {
                closeCachedSessionFile(sessionId);
                if (openedHere) {
                    closeQuietly(pfd);
                }
                resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
            } catch (RuntimeException e) {
                closeCachedSessionFile(sessionId);
                if (openedHere) {
                    closeQuietly(pfd);
                }
                resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
            }
        });
    }

    private void readChunkByInputStreamSafe(
            PluginCall call,
            String sessionId,
            LibraryBookRecord book,
            Uri uri,
            long offset,
            int maxBytes) {
        try {
            readChunkByInputStream(call, sessionId, book, uri, offset, maxBytes);
        } catch (RuntimeException e) {
            closeCachedSessionFile(sessionId);
            resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
        }
    }

    private void readChunkByInputStream(
            PluginCall call,
            String sessionId,
            LibraryBookRecord book,
            Uri uri,
            long offset,
            int maxBytes) {
        InputStream in = null;
        try {
            in = getContext().getContentResolver().openInputStream(uri);
            if (in == null) {
                closeCachedSessionFile(sessionId);
                resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
                return;
            }
            long skipped = 0L;
            byte[] skipBuffer = new byte[8192];
            while (skipped < offset) {
                long remaining = offset - skipped;
                int want = (int) Math.min((long) skipBuffer.length, remaining);
                int read = in.read(skipBuffer, 0, want);
                if (read < 0) {
                    JSObject value = new JSObject();
                    value.put("sessionId", sessionId);
                    value.put("offset", offset);
                    value.put("totalBytes", skipped);
                    value.put("eof", true);
                    value.put("dataBase64", "");
                    resolveOk(call, value);
                    return;
                }
                skipped += (long) read;
                if (skipped > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                    resolveError(call, SafeErrorCode.QUOTA_EXCEEDED);
                    return;
                }
            }

            byte[] buffer = new byte[maxBytes];
            int totalRead = 0;
            while (totalRead < maxBytes) {
                int read = in.read(buffer, totalRead, maxBytes - totalRead);
                if (read < 0) {
                    break;
                }
                totalRead += read;
                if ((offset + (long) totalRead) > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                    resolveError(call, SafeErrorCode.QUOTA_EXCEEDED);
                    return;
                }
            }

            boolean eof = false;
            if (totalRead == 0) {
                eof = true;
            } else {
                int peek = in.read();
                eof = peek < 0;
                if (!eof && (offset + (long) totalRead) >= EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                    resolveError(call, SafeErrorCode.QUOTA_EXCEEDED);
                    return;
                }
            }

            long totalBytes;
            if (eof) {
                totalBytes = offset + (long) totalRead;
                if (totalBytes > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                    resolveError(call, SafeErrorCode.QUOTA_EXCEEDED);
                    return;
                }
            } else {
                long known = book == null ? 0L : book.byteLength();
                long lowerBound = Math.max(offset + (long) totalRead + 1L, known);
                totalBytes = Math.min(EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES, lowerBound);
            }

            byte[] payload = totalRead == buffer.length ? buffer : Arrays.copyOf(buffer, totalRead);
            JSObject value = new JSObject();
            value.put("sessionId", sessionId);
            value.put("offset", offset);
            value.put("totalBytes", totalBytes);
            value.put("eof", eof);
            value.put("dataBase64", Base64.encodeToString(payload, Base64.NO_WRAP));
            resolveOk(call, value);
        } catch (SecurityException e) {
            closeCachedSessionFile(sessionId);
            resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
        } catch (FileNotFoundException e) {
            closeCachedSessionFile(sessionId);
            resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
        } catch (IOException e) {
            closeCachedSessionFile(sessionId);
            resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
        } catch (RuntimeException e) {
            closeCachedSessionFile(sessionId);
            resolveError(call, SafeErrorCode.SOURCE_UNREADABLE);
        } finally {
            closeQuietly(in);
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
            String localDeviceId = peerClient != null ? peerClient.getDeviceId() : null;
            BridgeResult<LibraryBookRecord> result = service.saveLocator(
                    sessionId,
                    bookId,
                    locatorJson,
                    progress,
                    System.currentTimeMillis(),
                    localDeviceId);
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
            LibraryBookRecord existing;
            UriBindingRecord existingBinding;
            AndroidCoverStore covers;
            synchronized (lock) {
                existing = store == null ? null : store.getBook(bookId);
                existingBinding = store == null ? null : store.getUriBinding(bookId);
                covers = coverStore;
            }
            BridgeResult<Void> result = service.removeBook(bookId, true);
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            if (existing != null && covers != null) {
                covers.deleteCoverIfPresent(existing.bookId(), existing.coverKey());
            }
            if (existingBinding != null && existingBinding.documentUri() != null) {
                File receivedFile = resolveReceivedBookFile(existingBinding.documentUri());
                if (receivedFile != null && receivedFile.isFile()) {
                    // Private peer-downloaded copy in app filesDir; original user SAF files are never touched.
                    receivedFile.delete();
                }
            }
            closeCachedSessionFilesForBook(bookId);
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
            resolveOk(call, settingsToJson(result.value()));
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
            String localDeviceId = peerClient != null ? peerClient.getDeviceId() : null;
            String preferredFont = existing.preferredFontFamily();
            if (call.getData().has("appearance") && !call.getData().isNull("appearance")) {
                JSObject appObj = call.getObject("appearance");
                if (appObj != null && appObj.has("fontFamily") && !appObj.isNull("fontFamily")) {
                    preferredFont = appObj.getString("fontFamily");
                }
            }
            BridgeResult<AppSettingsRecord> result = service.saveSettings(
                    mode,
                    pageLayout,
                    appearanceJson,
                    System.currentTimeMillis(),
                    localDeviceId,
                    preferredFont);
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            resolveOk(call, settingsToJson(result.value()));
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
        final FontCatalogManager fonts;
        synchronized (lock) {
            fonts = fontCatalogManager;
        }
        if (fonts == null || serviceOrUnavailable(call) == null) {
            return;
        }
        executeIo(call, () -> {
            BridgeResult<List<FontStatusItem>> result = fonts.listFonts();
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            JSArray arr = new JSArray();
            for (FontStatusItem font : result.value()) {
                JSObject obj = new JSObject();
                obj.put("fontId", font.fontId());
                obj.put("familyName", font.familyName());
                obj.put("label", font.label());
                obj.put("sourceKind", font.sourceKind());
                obj.put("bundled", font.bundled());
                obj.put("installed", font.installed());
                obj.put("installedAt", font.installedAt());
                JSObject license = new JSObject();
                license.put("name", font.license().name());
                license.put("url", font.license().url());
                license.put("copyright", font.license().copyright());
                obj.put("license", license);
                arr.put(obj);
            }
            resolveOk(call, arr);
        });
    }

    @PluginMethod
    public void downloadFont(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "fontId" })) {
            return;
        }
        JSObject data = call.getData();
        if (data == null || !data.has("fontId") || data.isNull("fontId")) {
            resolveInvalidRequest(call);
            return;
        }
        Object rawFontId = data.opt("fontId");
        if (!(rawFontId instanceof String)) {
            resolveInvalidRequest(call);
            return;
        }
        String fontId = (String) rawFontId;
        if (fontId.isBlank()) {
            resolveInvalidRequest(call);
            return;
        }
        final FontCatalogManager fonts;
        synchronized (lock) {
            fonts = fontCatalogManager;
        }
        if (fonts == null || serviceOrUnavailable(call) == null) {
            return;
        }
        executeIo(call, () -> {
            BridgeResult<FontStatusItem> result = fonts.downloadFont(fontId, System.currentTimeMillis());
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            FontStatusItem font = result.value();
            JSObject obj = new JSObject();
            obj.put("fontId", font.fontId());
            obj.put("familyName", font.familyName());
            obj.put("label", font.label());
            obj.put("sourceKind", font.sourceKind());
            obj.put("bundled", font.bundled());
            obj.put("installed", font.installed());
            obj.put("installedAt", font.installedAt());
            JSObject license = new JSObject();
            license.put("name", font.license().name());
            license.put("url", font.license().url());
            license.put("copyright", font.license().copyright());
            obj.put("license", license);
            resolveOk(call, obj);
        });
    }

    @PluginMethod
    public void getFontData(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "fontId" })) {
            return;
        }
        JSObject data = call.getData();
        if (data == null || !data.has("fontId") || data.isNull("fontId")) {
            resolveInvalidRequest(call);
            return;
        }
        Object rawFontId = data.opt("fontId");
        if (!(rawFontId instanceof String)) {
            resolveInvalidRequest(call);
            return;
        }
        String fontId = (String) rawFontId;
        if (fontId.isBlank()) {
            resolveInvalidRequest(call);
            return;
        }
        final FontCatalogManager fonts;
        synchronized (lock) {
            fonts = fontCatalogManager;
        }
        if (fonts == null || serviceOrUnavailable(call) == null) {
            return;
        }
        executeIo(call, () -> {
            BridgeResult<FontDataPayload> result = fonts.getFontData(fontId);
            if (!result.ok()) {
                resolveBridgeError(call, result);
                return;
            }
            FontDataPayload payload = result.value();
            JSObject obj = new JSObject();
            obj.put("fontId", payload.fontId());
            obj.put("familyName", payload.familyName());
            obj.put("mime", payload.mime());
            obj.put("dataBase64", payload.data());
            resolveOk(call, obj);
        });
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

    @PluginMethod
    public void pickBooks(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        if (serviceOrUnavailable(call) == null) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/epub+zip", "application/octet-stream" });
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, intent, ACTION_PICK_BOOKS);
    }

    @ActivityCallback
    private void pickBooksResult(PluginCall call, ActivityResult result) {
        if (call == null) {
            return;
        }
        if (!authorize(call)) {
            return;
        }
        if (serviceOrUnavailable(call) == null) {
            return;
        }
        if (result == null || result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) {
            resolveOk(call, buildBatchResult(true, ImportEntryPoint.PICKER, new JSArray()));
            return;
        }
        List<Uri> uris = collectUris(result.getData());
        if (uris.isEmpty()) {
            resolveOk(call, buildBatchResult(true, ImportEntryPoint.PICKER, new JSArray()));
            return;
        }
        executeIo(call, () -> {
            JSArray items = new JSArray();
            for (Uri uri : uris) {
                items.put(processImportUri(uri, ImportEntryPoint.PICKER, true));
            }
            resolveOk(call, buildBatchResult(false, ImportEntryPoint.PICKER, items));
        });
    }

    @PluginMethod
    public void consumePendingImports(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        if (serviceOrUnavailable(call) == null) {
            return;
        }
        final List<MainActivity.PendingExternalImport> pending;
        if (getActivity() instanceof MainActivity) {
            pending = ((MainActivity) getActivity()).drainPendingExternalImports();
        } else {
            pending = java.util.Collections.emptyList();
        }
        if (pending.isEmpty()) {
            resolveOk(call, buildBatchResult(false, ImportEntryPoint.OPEN_WITH, new JSArray()));
            return;
        }
        executeIo(call, () -> {
            JSArray items = new JSArray();
            ImportEntryPoint lastEntryPoint = ImportEntryPoint.OPEN_WITH;
            for (MainActivity.PendingExternalImport item : pending) {
                lastEntryPoint = item.entryPoint();
                items.put(processImportUri(item.uri(), item.entryPoint(), item.persistableFlagOffered()));
            }
            resolveOk(call, buildBatchResult(false, lastEntryPoint, items));
        });
    }

    @PluginMethod
    public void resolveImportConflict(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String pendingToken = requireUuidField(call, "pendingToken");
        if (pendingToken == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "pendingToken", "action" })) {
            return;
        }
        String action = call.getString("action");
        if (action == null || (!"replace".equals(action) && !"add_separately".equals(action) && !"cancel".equals(action))) {
            resolveInvalidRequest(call);
            return;
        }
        final ImportCoordinator coordinator;
        final AndroidCoverStore covers;
        synchronized (lock) {
            coordinator = importCoordinator;
            covers = coverStore;
        }
        if (coordinator == null || covers == null || serviceOrUnavailable(call) == null) {
            return;
        }
        executeIo(call, () -> {
            ImportEvaluationOutcome outcome = coordinator.resolveConflict(
                    pendingToken,
                    action,
                    coverCallback(covers),
                    System.currentTimeMillis());
            if ("replace".equals(action) && outcome != null && outcome.existingBookId() != null) {
                closeCachedSessionFilesForBook(outcome.existingBookId());
            }
            resolveOk(call, outcomeToJson(outcome));
        });
    }

    @PluginMethod
    public void recoverTemporaryGrant(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        String pendingToken = requireUuidField(call, "pendingToken");
        if (pendingToken == null) {
            return;
        }
        if (!rejectUnknownKeys(call, new String[] { "pendingToken" })) {
            return;
        }
        if (serviceOrUnavailable(call) == null) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/epub+zip", "application/octet-stream" });
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        // Stash token in call extra data is not supported; use plugin call data (already present).
        startActivityForResult(call, intent, ACTION_RECOVER_TEMP_GRANT);
    }

    @ActivityCallback
    private void recoverTemporaryGrantResult(PluginCall call, ActivityResult result) {
        if (call == null) {
            return;
        }
        if (!authorize(call)) {
            return;
        }
        final ImportCoordinator coordinator;
        final AndroidCoverStore covers;
        synchronized (lock) {
            coordinator = importCoordinator;
            covers = coverStore;
        }
        if (coordinator == null || covers == null || serviceOrUnavailable(call) == null) {
            return;
        }
        String pendingToken = call.getString("pendingToken");
        if (!BridgeRequestValidator.isValidUuid(pendingToken)) {
            resolveInvalidRequest(call);
            return;
        }
        if (result == null || result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) {
            JSObject value = new JSObject();
            value.put("cancelled", true);
            value.put("item", JSObject.NULL);
            resolveOk(call, value);
            return;
        }
        Uri uri = result.getData().getData();
        if (uri == null) {
            JSObject value = new JSObject();
            value.put("cancelled", true);
            value.put("item", JSObject.NULL);
            resolveOk(call, value);
            return;
        }
        if (!"content".equalsIgnoreCase(uri.getScheme())) {
            JSObject value = new JSObject();
            value.put("cancelled", false);
            value.put("item", errorItem(SafeErrorCode.INVALID_REQUEST, "Only Android content URIs are supported."));
            resolveOk(call, value);
            return;
        }
        executeIo(call, () -> {
            ImportEvaluationOutcome outcome = recoverTemporaryGrantInternal(coordinator, covers, pendingToken, uri);
            JSObject value = new JSObject();
            value.put("cancelled", false);
            value.put("item", outcomeToJson(outcome));
            resolveOk(call, value);
        });
    }

    @PluginMethod
    public void getBookCover(PluginCall call) {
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
        final AndroidCoverStore covers;
        synchronized (lock) {
            covers = coverStore;
        }
        if (covers == null || serviceOrUnavailable(call) == null) {
            return;
        }
        executeIo(call, () -> {
            LibraryBookRecord book;
            synchronized (lock) {
                book = store == null ? null : store.getBook(bookId);
            }
            if (book == null) {
                resolveError(call, SafeErrorCode.NOT_FOUND);
                return;
            }
            String dataUrl = null;
            if (book.coverKey() != null && book.coverMime() != null) {
                try {
                    dataUrl = covers.readCoverDataUrl(book.bookId(), book.coverMime(), book.coverKey());
                } catch (Exception e) {
                    dataUrl = null;
                }
            }
            JSObject value = new JSObject();
            value.put("bookId", book.bookId());
            if (dataUrl == null) {
                value.put("dataUrl", JSObject.NULL);
            } else {
                value.put("dataUrl", dataUrl);
            }
            resolveOk(call, value);
        });
    }

    private ImportEvaluationOutcome recoverTemporaryGrantInternal(
            ImportCoordinator coordinator,
            AndroidCoverStore covers,
            String pendingToken,
            Uri uri) {
        boolean persisted = takePersistableReadPermission(uri);
        if (!persisted) {
            return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_UNREADABLE, "Leaf needs persistent access to keep this book in your library.");
        }
        GuardedEpubValidator validator = newValidator();
        EpubValidationResult validation = validateUri(validator, uri);
        if (!validation.ok()) {
            SafeErrorCode code = validation.errorCode() == null ? SafeErrorCode.INVALID_EPUB : validation.errorCode();
            return ImportEvaluationOutcome.error(code, validation.message());
        }
        String authority = uri.getAuthority() == null ? "unknown" : uri.getAuthority();
        return coordinator.completeTemporaryGrantRecovery(
                pendingToken,
                validation.value(),
                uri.toString(),
                authority,
                true,
                coverCallback(covers),
                System.currentTimeMillis());
    }

    private JSObject processImportUri(Uri uri, ImportEntryPoint entryPoint, boolean persistableOffered) {
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) {
            return errorItem(SafeErrorCode.INVALID_REQUEST, "Only Android content URIs are supported.");
        }
        boolean grantPersisted = false;
        if (persistableOffered) {
            grantPersisted = takePersistableReadPermission(uri);
        }
        GuardedEpubValidator validator = newValidator();
        EpubValidationResult validation = validateUri(validator, uri);
        if (!validation.ok()) {
            return errorItem(validation.errorCode(), validation.message());
        }
        ValidatedEpub epub = validation.value();
        String authority = uri.getAuthority() == null ? "unknown" : uri.getAuthority();
        ImportCoordinator coordinator;
        AndroidCoverStore covers;
        synchronized (lock) {
            coordinator = importCoordinator;
            covers = coverStore;
        }
        if (coordinator == null || covers == null) {
            return errorItem(SafeErrorCode.SERVICE_UNAVAILABLE, "Leaf is not ready to import books.");
        }
        ImportEvaluationOutcome outcome = coordinator.evaluateValidatedImport(
                epub,
                uri.toString(),
                authority,
                grantPersisted,
                entryPoint,
                System.currentTimeMillis(),
                coverCallback(covers));
        return outcomeToJson(outcome);
    }

    private GuardedEpubValidator newValidator() {
        ImageBoundsProber prober = new AndroidImageBoundsProber(new HeaderImageBoundsProber());
        return new GuardedEpubValidator(EpubBudgetLimits.defaults(), prober);
    }

    private EpubValidationResult validateUri(GuardedEpubValidator validator, Uri uri) {
        try {
            final File receivedFile = uri == null ? null : resolveReceivedBookFile(uri.toString());
            return validator.validate(new BoundedInputSupplier() {
                @Override
                public InputStream open() throws IOException {
                    if (receivedFile != null) {
                        return new FileInputStream(receivedFile);
                    }
                    InputStream in = getContext().getContentResolver().openInputStream(uri);
                    if (in == null) {
                        throw new IOException("Unable to open source.");
                    }
                    return in;
                }
            });
        } catch (RuntimeException e) {
            return EpubValidationResult.failure(SafeErrorCode.SOURCE_UNREADABLE, "The selected file could not be read.");
        }
    }

    private File getReceivedBooksDir() {
        File dir = new File(getContext().getFilesDir(), "received_books");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    private File resolveReceivedBookFile(String documentUri) {
        if (documentUri == null || !documentUri.startsWith(RECEIVED_URI_PREFIX)) {
            return null;
        }
        String fileName = documentUri.substring(RECEIVED_URI_PREFIX.length());
        if (!fileName.matches("^[0-9a-f]{64}\\.epub$")) {
            return null;
        }
        try {
            File dir = getReceivedBooksDir().getCanonicalFile();
            File candidate = new File(dir, fileName).getCanonicalFile();
            if (!dir.equals(candidate.getParentFile())) {
                return null;
            }
            return candidate;
        } catch (IOException e) {
            return null;
        }
    }

    private boolean takePersistableReadPermission(Uri uri) {
        try {
            getContext().getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<Uri> collectUris(Intent data) {
        List<Uri> out = new ArrayList<Uri>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                ClipData.Item item = clip.getItemAt(i);
                if (item == null) {
                    continue;
                }
                Uri uri = item.getUri();
                if (uri != null) {
                    out.add(uri);
                }
            }
        }
        if (out.isEmpty()) {
            Uri single = data.getData();
            if (single != null) {
                out.add(single);
            }
        }
        return out;
    }

    private CoverPersistCallback coverCallback(final AndroidCoverStore covers) {
        return new CoverPersistCallback() {
            @Override
            public String saveCover(String bookId, String mime, byte[] bytes) throws IOException {
                return covers.saveCover(bookId, mime, bytes);
            }

            @Override
            public void deleteCover(String bookId, String coverKey) throws IOException {
                covers.deleteCover(bookId, coverKey);
            }
        };
    }

    private void executeIo(PluginCall call, Runnable task) {
        ExecutorService executor;
        synchronized (lock) {
            executor = ioExecutor;
        }
        if (executor == null) {
            resolveServiceUnavailable(call);
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    task.run();
                } catch (RuntimeException e) {
                    resolveServiceUnavailable(call);
                }
            });
        } catch (RuntimeException e) {
            resolveServiceUnavailable(call);
        }
    }

    private void closeCachedSessionFile(String sessionId) {
        if (sessionId == null) {
            return;
        }
        CachedSessionFile cached = null;
        synchronized (archiveCacheLock) {
            cached = cachedSessionFiles.remove(sessionId);
        }
        closeCachedSessionFileQuietly(cached);
    }

    private void closeCachedSessionFilesForBook(String bookId) {
        if (bookId == null) {
            return;
        }
        List<CachedSessionFile> toClose = new ArrayList<CachedSessionFile>();
        synchronized (archiveCacheLock) {
            Iterator<Map.Entry<String, CachedSessionFile>> it = cachedSessionFiles.entrySet().iterator();
            while (it.hasNext()) {
                CachedSessionFile cached = it.next().getValue();
                if (cached != null && bookId.equals(cached.bookId)) {
                    toClose.add(cached);
                    it.remove();
                }
            }
        }
        for (int i = 0; i < toClose.size(); i++) {
            closeCachedSessionFileQuietly(toClose.get(i));
        }
    }

    private void closeAllCachedSessionFiles() {
        List<CachedSessionFile> toClose = new ArrayList<CachedSessionFile>();
        synchronized (archiveCacheLock) {
            toClose.addAll(cachedSessionFiles.values());
            cachedSessionFiles.clear();
        }
        for (int i = 0; i < toClose.size(); i++) {
            closeCachedSessionFileQuietly(toClose.get(i));
        }
    }

    private static void closeCachedSessionFileQuietly(CachedSessionFile cached) {
        if (cached == null || cached.pfd == null) {
            return;
        }
        try {
            cached.pfd.close();
        } catch (IOException ignored) {
            // No sensitive details.
        } catch (RuntimeException ignored) {
            // No sensitive details.
        }
    }

    private void cacheSessionFile(String sessionId, CachedSessionFile candidate) {
        if (sessionId == null || candidate == null) {
            closeCachedSessionFileQuietly(candidate);
            return;
        }
        CachedSessionFile evicted = null;
        synchronized (archiveCacheLock) {
            CachedSessionFile existing = cachedSessionFiles.remove(sessionId);
            if (existing != null && existing.pfd != candidate.pfd) {
                closeCachedSessionFileQuietly(existing);
            }
            while (cachedSessionFiles.size() >= MAX_CACHED_SESSION_FILES) {
                Iterator<Map.Entry<String, CachedSessionFile>> it = cachedSessionFiles.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                Map.Entry<String, CachedSessionFile> eldest = it.next();
                evicted = eldest.getValue();
                it.remove();
                closeCachedSessionFileQuietly(evicted);
            }
            cachedSessionFiles.put(sessionId, candidate);
        }
    }

    private CachedSessionFile getCachedSessionFile(
            String sessionId,
            int accessGeneration,
            String documentUri) {
        synchronized (archiveCacheLock) {
            CachedSessionFile cached = cachedSessionFiles.get(sessionId);
            if (cached == null) {
                return null;
            }
            if (cached.accessGeneration != accessGeneration
                    || cached.documentUri == null
                    || !cached.documentUri.equals(documentUri)) {
                cachedSessionFiles.remove(sessionId);
                closeCachedSessionFileQuietly(cached);
                return null;
            }
            return cached;
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) {
            return;
        }
        try {
            pfd.close();
        } catch (IOException ignored) {
            // No sensitive details.
        } catch (RuntimeException ignored) {
            // No sensitive details.
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // No sensitive details.
        } catch (RuntimeException ignored) {
            // No sensitive details.
        }
    }

    private static JSObject buildBatchResult(boolean cancelled, ImportEntryPoint entryPoint, JSArray items) {
        JSObject value = new JSObject();
        value.put("cancelled", cancelled);
        value.put("entryPoint", entryPointName(entryPoint));
        value.put("items", items);
        return value;
    }

    private static String entryPointName(ImportEntryPoint entryPoint) {
        if (entryPoint == null) {
            return "picker";
        }
        switch (entryPoint) {
            case OPEN_WITH:
                return "open_with";
            case SHARE_TO_LEAF:
                return "share_to_leaf";
            case PICKER:
            default:
                return "picker";
        }
    }

    private static JSObject outcomeToJson(ImportEvaluationOutcome outcome) {
        JSObject obj = new JSObject();
        obj.put("outcome", outcomeStatusName(outcome.status()));
        if (outcome.book() != null) {
            obj.put("book", bookToJson(outcome.book()));
        } else {
            obj.put("book", JSObject.NULL);
        }
        obj.put("shouldOpenReader", outcome.shouldOpenReader());
        putNullableString(obj, "pendingToken", outcome.pendingToken());
        putNullableString(obj, "existingBookId", outcome.existingBookId());
        putNullableString(obj, "existingTitle", outcome.existingTitle());
        putNullableString(obj, "candidateTitle", outcome.candidateTitle());
        obj.put("canAddSeparately", outcome.canAddSeparately());
        obj.put("locatorReset", outcome.locatorReset());
        if (outcome.errorCode() == null) {
            obj.put("errorCode", JSObject.NULL);
        } else {
            obj.put("errorCode", outcome.errorCode().name());
        }
        putNullableString(obj, "message", outcome.message());
        return obj;
    }

    private static JSObject errorItem(SafeErrorCode code, String message) {
        JSObject obj = new JSObject();
        obj.put("outcome", "error");
        obj.put("book", JSObject.NULL);
        obj.put("shouldOpenReader", false);
        obj.put("pendingToken", JSObject.NULL);
        obj.put("existingBookId", JSObject.NULL);
        obj.put("existingTitle", JSObject.NULL);
        obj.put("candidateTitle", JSObject.NULL);
        obj.put("canAddSeparately", false);
        obj.put("locatorReset", false);
        obj.put("errorCode", code == null ? SafeErrorCode.INVALID_EPUB.name() : code.name());
        obj.put("message", message == null ? "The selected file could not be imported." : message);
        return obj;
    }

    private static String outcomeStatusName(ImportEvaluationOutcome.Status status) {
        if (status == null) {
            return "error";
        }
        switch (status) {
            case IMPORTED:
                return "imported";
            case DUPLICATE_PRESERVED:
                return "duplicate_preserved";
            case NEEDS_PERSISTENT_PICK:
                return "needs_persistent_pick";
            case NEEDS_REPLACEMENT_CONFIRMATION:
                return "needs_replacement_confirmation";
            case NEEDS_PACKAGE_CONFLICT_CHOICE:
                return "needs_package_conflict_choice";
            case CANCELLED:
                return "cancelled";
            case ERROR:
            default:
                return "error";
        }
    }

    private static void putNullableString(JSObject obj, String key, String value) {
        if (value == null) {
            obj.put(key, JSObject.NULL);
        } else {
            obj.put(key, value);
        }
    }
    // ---- existing helper methods (origin/auth/validation/json) ----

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

    private static long requireIntegralLongField(PluginCall call, String field) {
        JSObject data = call.getData();
        if (data == null || !data.has(field) || data.isNull(field)) {
            throw new IllegalArgumentException("missing");
        }
        Object raw;
        try {
            raw = data.get(field);
        } catch (JSONException e) {
            throw new IllegalArgumentException("missing", e);
        }
        if (!(raw instanceof Number) || raw instanceof Boolean) {
            throw new IllegalArgumentException("not-number");
        }
        double numeric = ((Number) raw).doubleValue();
        if (Double.isNaN(numeric) || Double.isInfinite(numeric) || numeric % 1.0 != 0.0) {
            throw new IllegalArgumentException("not-integral");
        }
        if (numeric < (double) Long.MIN_VALUE || numeric > (double) Long.MAX_VALUE) {
            throw new IllegalArgumentException("out-of-range");
        }
        return (long) numeric;
    }

    private static int requireIntegralIntField(PluginCall call, String field) {
        long value = requireIntegralLongField(call, field);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("out-of-range");
        }
        return (int) value;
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

    private static JSObject settingsToJson(AppSettingsRecord record) {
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

    @PluginMethod
    public void revalidateLibrary(PluginCall call) {
        if (!authorize(call)) {
            return;
        }
        if (!requireEmptyRequest(call)) {
            return;
        }
        final SourceRevalidationCoordinator coordinator;
        final AndroidCoverStore covers;
        synchronized (lock) {
            coordinator = revalidationCoordinator;
            covers = coverStore;
        }
        if (coordinator == null || covers == null || serviceOrUnavailable(call) == null) {
            return;
        }
        executeIo(call, () -> {
            closeAllCachedSessionFiles();
            RevalidationSummary summary = coordinator.revalidateAll(
                    new AndroidSourceProbeAdapter(),
                    coverCallback(covers),
                    System.currentTimeMillis());
            JSObject value = new JSObject();
            value.put("checkedCount", summary.checkedCount());
            value.put("updatedCount", summary.updatedCount());
            value.put("erasedCount", summary.erasedCount());
            JSArray books = new JSArray();
            for (LibraryBookRecord book : summary.books()) {
                books.put(bookToJson(book));
            }
            value.put("books", books);
            resolveOk(call, value);
        });
    }

    @PluginMethod
    public void prepareOpenBook(PluginCall call) {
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
        final SourceRevalidationCoordinator coordinator;
        final AndroidCoverStore covers;
        synchronized (lock) {
            coordinator = revalidationCoordinator;
            covers = coverStore;
        }
        if (coordinator == null || covers == null || serviceOrUnavailable(call) == null) {
            return;
        }
        executeIo(call, () -> {
            closeCachedSessionFilesForBook(bookId);
            PreOpenOutcome outcome = coordinator.prepareOpenBook(
                    bookId,
                    new AndroidSourceProbeAdapter(),
                    new AndroidChangedEpubValidator(),
                    coverCallback(covers),
                    System.currentTimeMillis());
            if (outcome == null || outcome.status() != PreOpenOutcome.Status.OPENED) {
                closeCachedSessionFilesForBook(bookId);
            } else {
                setReaderSelectionMenuSuppressed(true);
            }
            resolveOk(call, preOpenOutcomeToJson(outcome));
        });
    }

    @PluginMethod
    public void relinkBook(PluginCall call) {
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
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/epub+zip", "application/octet-stream" });
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, intent, ACTION_RELINK_BOOK);
    }

    @ActivityCallback
    private void relinkBookResult(PluginCall call, ActivityResult result) {
        if (call == null) {
            return;
        }
        if (!authorize(call)) {
            return;
        }
        final SourceRevalidationCoordinator coordinator;
        final AndroidCoverStore covers;
        synchronized (lock) {
            coordinator = revalidationCoordinator;
            covers = coverStore;
        }
        if (coordinator == null || covers == null || serviceOrUnavailable(call) == null) {
            return;
        }
        String bookId = call.getString("bookId");
        if (!BridgeRequestValidator.isValidUuid(bookId)) {
            resolveInvalidRequest(call);
            return;
        }
        closeCachedSessionFilesForBook(bookId);
        if (result == null || result.getResultCode() != android.app.Activity.RESULT_OK || result.getData() == null) {
            JSObject value = new JSObject();
            value.put("cancelled", true);
            value.put("item", JSObject.NULL);
            resolveOk(call, value);
            return;
        }
        Uri uri = result.getData().getData();
        if (uri == null) {
            JSObject value = new JSObject();
            value.put("cancelled", true);
            value.put("item", JSObject.NULL);
            resolveOk(call, value);
            return;
        }
        if (!"content".equalsIgnoreCase(uri.getScheme())) {
            JSObject value = new JSObject();
            value.put("cancelled", false);
            value.put("item", errorItem(SafeErrorCode.INVALID_REQUEST, "Only Android content URIs are supported."));
            resolveOk(call, value);
            return;
        }
        executeIo(call, () -> {
            closeCachedSessionFilesForBook(bookId);
            boolean persisted = takePersistableReadPermission(uri);
            if (!persisted) {
                JSObject value = new JSObject();
                value.put("cancelled", false);
                value.put("item", errorItem(SafeErrorCode.SOURCE_UNREADABLE, "Leaf needs persistent access to keep this book in your library."));
                resolveOk(call, value);
                return;
            }
            GuardedEpubValidator validator = newValidator();
            EpubValidationResult validation = validateUri(validator, uri);
            if (!validation.ok()) {
                JSObject value = new JSObject();
                value.put("cancelled", false);
                value.put("item", errorItem(validation.errorCode(), validation.message()));
                resolveOk(call, value);
                return;
            }
            String authority = uri.getAuthority() == null ? "unknown" : uri.getAuthority();
            ImportEvaluationOutcome outcome = coordinator.relinkExistingBook(
                    bookId,
                    validation.value(),
                    uri.toString(),
                    authority,
                    true,
                    coverCallback(covers),
                    System.currentTimeMillis());
            closeCachedSessionFilesForBook(bookId);
            JSObject value = new JSObject();
            value.put("cancelled", false);
            value.put("item", outcomeToJson(outcome));
            resolveOk(call, value);
        });
    }

    private JSObject preOpenOutcomeToJson(PreOpenOutcome outcome) {
        JSObject value = new JSObject();
        value.put("outcome", preOpenStatusName(outcome.status()));
        if (outcome.session() != null && outcome.book() != null) {
            JSObject session = new JSObject();
            session.put("sessionId", outcome.session().sessionId());
            session.put("bookId", outcome.session().bookId());
            session.put("accessGeneration", outcome.session().accessGeneration());
            session.put("progress", outcome.book().progress());
            Object locatorValue = locatorJsonToValue(outcome.book().locatorJson());
            if (locatorValue == INVALID_LOCATOR_SENTINEL) {
                locatorValue = JSONObject.NULL;
            }
            session.put("locator", locatorValue);
            value.put("session", session);
        } else {
            value.put("session", JSObject.NULL);
        }
        if (outcome.book() != null) {
            value.put("book", bookToJson(outcome.book()));
        } else {
            value.put("book", JSObject.NULL);
        }
        if (outcome.conflictOutcome() != null) {
            value.put("conflictItem", outcomeToJson(outcome.conflictOutcome()));
        } else {
            value.put("conflictItem", JSObject.NULL);
        }
        value.put("cloudOfflineHint", outcome.cloudOfflineHint());
        if (outcome.errorCode() == null) {
            value.put("errorCode", JSObject.NULL);
        } else {
            value.put("errorCode", outcome.errorCode().name());
        }
        value.put("message", outcome.message() == null ? "" : outcome.message());
        return value;
    }

    private static String preOpenStatusName(PreOpenOutcome.Status status) {
        if (status == null) {
            return "error";
        }
        switch (status) {
            case OPENED:
                return "opened";
            case SOURCE_CHANGED:
                return "source_changed";
            case UNAVAILABLE:
                return "unavailable";
            case ERASED:
                return "erased";
            case ERROR:
            default:
                return "error";
        }
    }

    private boolean hasPersistedReadPermission(Uri uri) {
        if (uri == null) {
            return false;
        }
        if (MediaStore.AUTHORITY.equals(uri.getAuthority())) {
            return true;
        }
        try {
            ContentResolver resolver = getContext().getContentResolver();
            List<android.content.UriPermission> permissions = resolver.getPersistedUriPermissions();
            if (permissions == null) {
                return false;
            }
            String target = uri.toString();
            String targetTreeId = null;
            if (DocumentsContract.isTreeUri(uri)) {
                try {
                    targetTreeId = DocumentsContract.getTreeDocumentId(uri);
                } catch (IllegalArgumentException ignored) {
                    targetTreeId = null;
                }
            }
            String targetAuthority = uri.getAuthority();
            for (android.content.UriPermission permission : permissions) {
                if (permission == null || !permission.isReadPermission()) {
                    continue;
                }
                Uri grantedUri = permission.getUri();
                if (grantedUri == null) {
                    continue;
                }
                if (target.equals(grantedUri.toString())) {
                    return true;
                }
                if (targetTreeId != null
                        && targetAuthority != null
                        && targetAuthority.equals(grantedUri.getAuthority())
                        && DocumentsContract.isTreeUri(grantedUri)) {
                    try {
                        String grantedTreeId = DocumentsContract.getTreeDocumentId(grantedUri);
                        if (targetTreeId.equals(grantedTreeId)) {
                            return true;
                        }
                    } catch (IllegalArgumentException ignored) {
                        // Continue checking other permissions
                    }
                }
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private SourceProbeSignal probeAvailabilityInternal(LibraryBookRecord book, UriBindingRecord binding) {
        String authority = binding.providerAuthority() == null ? "unknown" : binding.providerAuthority();
        File receivedFile = resolveReceivedBookFile(binding.documentUri());
        if (receivedFile != null) {
            if (receivedFile.isFile() && receivedFile.canRead()) {
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.READABLE, RECEIVED_AUTHORITY, null, false, true);
            }
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, RECEIVED_AUTHORITY, null, false, true);
        }
        Uri uri;
        try {
            uri = Uri.parse(binding.documentUri());
        } catch (RuntimeException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, binding.grantPersisted());
        }
        if (MediaStore.AUTHORITY.equals(uri.getAuthority())) {
            ParcelFileDescriptor pfd = null;
            try {
                pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
                if (pfd != null) {
                    return new SourceProbeSignal(SourceProbeSignal.ProbeState.READABLE, MediaStore.AUTHORITY, null, false, true);
                }
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, MediaStore.AUTHORITY, null, false, true);
            } catch (SecurityException e) {
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.PERMISSION_REVOKED, MediaStore.AUTHORITY, null, false, false);
            } catch (Exception e) {
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, MediaStore.AUTHORITY, null, false, true);
            } finally {
                closeQuietly(pfd);
            }
        }
        boolean grantPersisted = hasPersistedReadPermission(uri);
        if (!grantPersisted) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.PERMISSION_REVOKED, authority, null, false, false);
        }
        Cursor cursor = null;
        try {
            cursor = getContext().getContentResolver().query(
                    uri,
                    new String[] { DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_FLAGS },
                    null,
                    null,
                    null);
            if (cursor == null || !cursor.moveToFirst()) {
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, true);
            }
            int flagsIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS);
            if (flagsIndex >= 0 && !cursor.isNull(flagsIndex)) {
                int flags = cursor.getInt(flagsIndex);
                if ((flags & DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0) {
                    return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, true, true);
                }
            }
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.READABLE, authority, null, false, true);
        } catch (SecurityException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.PERMISSION_REVOKED, authority, null, false, hasPersistedReadPermission(uri));
        } catch (RuntimeException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, grantPersisted);
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (RuntimeException ignored) {
                    // ignore
                }
            }
        }
    }

    private SourceProbeSignal probeForOpenInternal(LibraryBookRecord book, UriBindingRecord binding) {
        String authority = binding.providerAuthority() == null ? "unknown" : binding.providerAuthority();
        File receivedFile = resolveReceivedBookFile(binding.documentUri());
        if (receivedFile != null) {
            if (!receivedFile.isFile() || !receivedFile.canRead()) {
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, RECEIVED_AUTHORITY, null, false, true);
            }
            InputStream in = null;
            try {
                in = new FileInputStream(receivedFile);
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                DigestInputStream digesting = new DigestInputStream(in, digest);
                byte[] buffer = new byte[8192];
                long total = 0L;
                int read;
                while ((read = digesting.read(buffer)) != -1) {
                    total += (long) read;
                    if (total > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                        return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, RECEIVED_AUTHORITY, null, false, true);
                    }
                }
                String sha = toHexLower(digest.digest());
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.READABLE, RECEIVED_AUTHORITY, sha, false, true);
            } catch (IOException | NoSuchAlgorithmException | RuntimeException e) {
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, RECEIVED_AUTHORITY, null, false, true);
            } finally {
                closeQuietly(in);
            }
        }
        Uri uri;
        try {
            uri = Uri.parse(binding.documentUri());
        } catch (RuntimeException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, binding.grantPersisted());
        }
        boolean grantPersisted = hasPersistedReadPermission(uri);
        if (!grantPersisted) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.PERMISSION_REVOKED, authority, null, false, false);
        }
        InputStream in = null;
        try {
            in = getContext().getContentResolver().openInputStream(uri);
            if (in == null) {
                return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, true);
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            DigestInputStream digesting = new DigestInputStream(in, digest);
            byte[] buffer = new byte[8192];
            long total = 0L;
            int read;
            while ((read = digesting.read(buffer)) != -1) {
                total += (long) read;
                if (total > EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                    return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, true);
                }
            }
            String sha = toHexLower(digest.digest());
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.READABLE, authority, sha, false, true);
        } catch (SecurityException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.PERMISSION_REVOKED, authority, null, false, hasPersistedReadPermission(uri));
        } catch (FileNotFoundException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, true);
        } catch (IOException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, true);
        } catch (NoSuchAlgorithmException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, true);
        } catch (RuntimeException e) {
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, authority, null, false, true);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // ignore
                } catch (RuntimeException ignored) {
                    // ignore
                }
            }
        }
    }

    private static String toHexLower(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        final char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            chars[i * 2] = hex[v >>> 4];
            chars[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(chars);
    }

    private static String formatTreeUriLabel(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            if (docId != null && !docId.isBlank()) {
                int colon = docId.indexOf(':');
                if (colon >= 0) {
                    String volume = docId.substring(0, colon);
                    String rel = docId.substring(colon + 1);
                    if ("primary".equalsIgnoreCase(volume)) {
                        return rel.isEmpty() ? "Internal storage" : rel;
                    }
                    return rel.isEmpty() ? volume : (volume + "/" + rel);
                }
                return docId;
            }
        } catch (IllegalArgumentException ignored) {
            // Fall through to path segment
        }
        String last = treeUri.getLastPathSegment();
        return (last == null || last.isBlank()) ? "Selected folder" : last;
    }

    private static String sanitizeReceivedEpubName(String title, String sha256) {
        String clean = title == null ? "" : title.replaceAll("\\.epub$", "")
                .replaceAll("[<>:\"/\\\\|?*\\x00-\\x1f]", " ")
                .replaceAll("\\s+", " ")
                .trim()
                .replaceAll("[. ]+$", "");
        if (clean.isEmpty()) {
            clean = "book-" + sha256.substring(0, 8);
        }
        if (clean.length() > 110) {
            clean = clean.substring(0, 110).trim();
        }
        return clean + ".epub";
    }

    private Uri saveTempEpubToSafTree(File tempFile, Uri treeUri, String fileName) {
        ContentResolver resolver = getContext().getContentResolver();
        String treeDocId = DocumentsContract.getTreeDocumentId(treeUri);
        Uri parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId);
        Uri createdUri = null;
        try {
            createdUri = DocumentsContract.createDocument(resolver, parentDocUri, "application/epub+zip", fileName);
            if (createdUri == null) {
                return null;
            }
            byte[] buf = new byte[65536];
            try (InputStream in = new FileInputStream(tempFile);
                 OutputStream out = resolver.openOutputStream(createdUri, "w")) {
                if (out == null) {
                    throw new IOException("Could not open output stream for selected folder.");
                }
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            tempFile.delete();
            return createdUri;
        } catch (Exception e) {
            if (createdUri != null) {
                try {
                    DocumentsContract.deleteDocument(resolver, createdUri);
                } catch (Exception ignored) {
                    // Best-effort cleanup of incomplete file
                }
            }
            return null;
        }
    }

    private Uri saveTempEpubToPublicBooksMediaStore(File tempFile, String fileName) {
        ContentResolver resolver = getContext().getContentResolver();
        Uri collection = MediaStore.Files.getContentUri("external");
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/epub+zip");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/Books/");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri itemUri = null;
        try {
            itemUri = resolver.insert(collection, values);
            if (itemUri == null) {
                return null;
            }
            byte[] buf = new byte[65536];
            try (InputStream in = new FileInputStream(tempFile);
                 OutputStream out = resolver.openOutputStream(itemUri, "w")) {
                if (out == null) {
                    throw new IOException("Could not open MediaStore output stream.");
                }
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(itemUri, done, null, null);
            tempFile.delete();
            return itemUri;
        } catch (Exception e) {
            if (itemUri != null) {
                try {
                    resolver.delete(itemUri, null, null);
                } catch (Exception ignored) {
                    // Best-effort cleanup
                }
            }
            return null;
        }
    }

    private final class AndroidBookTransferHostImpl implements AndroidPeerBookTransferHost {

        @Override
        public List<LocalCatalogBookInfo> listLocalCatalogBooks() {
            List<LibraryBookRecord> books;
            Map<String, UriBindingRecord> bindings = new LinkedHashMap<String, UriBindingRecord>();
            synchronized (lock) {
                if (store == null) {
                    return java.util.Collections.emptyList();
                }
                books = store.listBooksOrderedByLastOpened();
                for (LibraryBookRecord b : books) {
                    UriBindingRecord binding = store.getUriBinding(b.bookId());
                    if (binding != null) {
                        bindings.put(b.bookId(), binding);
                    }
                }
            }
            List<LocalCatalogBookInfo> out = new ArrayList<LocalCatalogBookInfo>(books.size());
            for (LibraryBookRecord book : books) {
                UriBindingRecord binding = bindings.get(book.bookId());
                Long sizeBytes = null;
                boolean available = false;
                if (binding != null && binding.documentUri() != null) {
                    File receivedFile = resolveReceivedBookFile(binding.documentUri());
                    if (receivedFile != null) {
                        if (receivedFile.isFile() && receivedFile.canRead()) {
                            long len = receivedFile.length();
                            if (len > 0L && len <= EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES) {
                                sizeBytes = Long.valueOf(len);
                                available = true;
                            }
                        }
                    } else if (book.availability() == BookAvailability.READABLE) {
                        try {
                            Uri uri = Uri.parse(binding.documentUri());
                            if ("content".equalsIgnoreCase(uri.getScheme()) && hasPersistedReadPermission(uri)) {
                                ParcelFileDescriptor pfd = null;
                                try {
                                    pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
                                    if (pfd != null) {
                                        long statSize = pfd.getStatSize();
                                        if (statSize >= 0L) {
                                            sizeBytes = Long.valueOf(statSize);
                                        }
                                        available = statSize <= EpubBudgetLimits.DEFAULT_MAX_ARCHIVE_BYTES;
                                    }
                                } finally {
                                    closeQuietly(pfd);
                                }
                            }
                        } catch (Exception ignored) {
                            available = false;
                        }
                    }
                }
                out.add(new LocalCatalogBookInfo(
                        book.contentSha256(),
                        book.title(),
                        book.author(),
                        book.packageIdHint(),
                        sizeBytes,
                        book.progress(),
                        book.lastOpenedAtEpochMs(),
                        available));
            }
            return out;
        }

        @Override
        public LocalBookStreamInfo openBookInputStream(String contentHash) {
            LibraryBookRecord book;
            UriBindingRecord binding;
            synchronized (lock) {
                if (store == null) {
                    return null;
                }
                book = store.getBookBySha256(contentHash);
                binding = book == null ? null : store.getUriBinding(book.bookId());
            }
            if (book == null || binding == null || binding.documentUri() == null) {
                return null;
            }
            File receivedFile = resolveReceivedBookFile(binding.documentUri());
            try {
                if (receivedFile != null) {
                    if (!receivedFile.isFile() || !receivedFile.canRead()) {
                        return null;
                    }
                    return new LocalBookStreamInfo(
                            book.contentSha256(),
                            book.title(),
                            book.author(),
                            book.packageIdHint(),
                            receivedFile.length(),
                            new FileInputStream(receivedFile));
                }
                Uri uri = Uri.parse(binding.documentUri());
                if (!"content".equalsIgnoreCase(uri.getScheme())) {
                    return null;
                }
                InputStream in = getContext().getContentResolver().openInputStream(uri);
                if (in == null) {
                    return null;
                }
                long fileSize = 0L;
                ParcelFileDescriptor pfd = null;
                try {
                    pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
                    if (pfd != null && pfd.getStatSize() > 0L) {
                        fileSize = pfd.getStatSize();
                    }
                } catch (Exception ignored) {
                    // Fallback to 0 when statSize is unavailable; sender measures exact stream length.
                } finally {
                    closeQuietly(pfd);
                }
                return new LocalBookStreamInfo(
                        book.contentSha256(),
                        book.title(),
                        book.author(),
                        book.packageIdHint(),
                        fileSize,
                        in);
            } catch (Exception e) {
                return null;
            }
        }

        @Override
        public LocalCatalogBookInfo isLocalBookReadableByHash(String contentHash) {
            LibraryBookRecord book;
            UriBindingRecord binding;
            synchronized (lock) {
                if (store == null) {
                    return null;
                }
                book = store.getBookBySha256(contentHash);
                binding = book == null ? null : store.getUriBinding(book.bookId());
            }
            if (book == null || binding == null || binding.documentUri() == null) {
                return null;
            }
            SourceProbeSignal signal = probeAvailabilityInternal(book, binding);
            if (signal.state() != SourceProbeSignal.ProbeState.READABLE) {
                return null;
            }
            return new LocalCatalogBookInfo(
                    book.contentSha256(),
                    book.title(),
                    book.author(),
                    book.packageIdHint(),
                    null,
                    book.progress(),
                    book.lastOpenedAtEpochMs(),
                    true);
        }

        @Override
        public ReceivedBookImportOutcome importReceivedBook(final File tempFile, String expectedSha256) {
            if (tempFile == null || !tempFile.isFile() || expectedSha256 == null
                    || !expectedSha256.matches("^[0-9a-f]{64}$")) {
                return new ReceivedBookImportOutcome(false, "error", null, null, null, "INVALID_EPUB");
            }
            GuardedEpubValidator validator = newValidator();
            EpubValidationResult validation = validator.validate(new BoundedInputSupplier() {
                @Override
                public InputStream open() throws IOException {
                    return new FileInputStream(tempFile);
                }
            });
            if (!validation.ok() || validation.value() == null) {
                String code = validation.errorCode() == null ? SafeErrorCode.INVALID_EPUB.name() : validation.errorCode().name();
                return new ReceivedBookImportOutcome(false, "error", null, null, null, code);
            }
            ValidatedEpub epub = validation.value();
            if (!expectedSha256.equals(epub.sha256())) {
                return new ReceivedBookImportOutcome(false, "error", null, null, null, SafeErrorCode.SOURCE_CHANGED.name());
            }

            String fileName = sanitizeReceivedEpubName(epub.title(), expectedSha256);
            String savedUriString = null;
            String savedAuthority = null;

            // 1. User-selected folder via SAF (e.g. Books folder on tablet/phone)
            String customTreeUriStr = peerClient == null ? null : peerClient.getReceivedBooksTreeUri();
            if (customTreeUriStr != null && !customTreeUriStr.isBlank()) {
                try {
                    Uri treeUri = Uri.parse(customTreeUriStr);
                    Uri safDocUri = saveTempEpubToSafTree(tempFile, treeUri, fileName);
                    if (safDocUri != null) {
                        savedUriString = safDocUri.toString();
                        savedAuthority = safDocUri.getAuthority() == null ? "com.android.externalstorage.documents" : safDocUri.getAuthority();
                    }
                } catch (RuntimeException ignored) {
                    // Fall through to default visible Documents/Books folder
                }
            }

            // 2. Default visible Documents/Books/ folder via MediaStore (zero extra permissions)
            if (savedUriString == null) {
                Uri mediaUri = saveTempEpubToPublicBooksMediaStore(tempFile, fileName);
                if (mediaUri != null) {
                    savedUriString = mediaUri.toString();
                    savedAuthority = MediaStore.AUTHORITY;
                }
            }

            // 3. Fallback to app-private received_books directory
            if (savedUriString == null) {
                File targetFile = new File(getReceivedBooksDir(), expectedSha256 + ".epub");
                try {
                    if (targetFile.exists()) {
                        targetFile.delete();
                    }
                    if (!tempFile.renameTo(targetFile)) {
                        byte[] buf = new byte[65536];
                        try (InputStream in = new FileInputStream(tempFile);
                             FileOutputStream out = new FileOutputStream(targetFile)) {
                            int n;
                            while ((n = in.read(buf)) != -1) {
                                out.write(buf, 0, n);
                            }
                            out.flush();
                        }
                        tempFile.delete();
                    }
                    savedUriString = RECEIVED_URI_PREFIX + expectedSha256 + ".epub";
                    savedAuthority = RECEIVED_AUTHORITY;
                } catch (IOException e) {
                    targetFile.delete();
                    return new ReceivedBookImportOutcome(false, "error", null, null, null, SafeErrorCode.SERVICE_UNAVAILABLE.name());
                }
            }

            final ImportCoordinator coordinator;
            final AndroidCoverStore covers;
            synchronized (lock) {
                coordinator = importCoordinator;
                covers = coverStore;
            }
            if (coordinator == null || covers == null) {
                return new ReceivedBookImportOutcome(false, "error", null, null, null, SafeErrorCode.SERVICE_UNAVAILABLE.name());
            }

            long nowMs = System.currentTimeMillis();
            ImportEvaluationOutcome outcome = coordinator.evaluateValidatedImport(
                    epub,
                    savedUriString,
                    savedAuthority,
                    true,
                    ImportEntryPoint.PICKER,
                    nowMs,
                    coverCallback(covers));

            if (outcome.status() == ImportEvaluationOutcome.Status.NEEDS_PACKAGE_CONFLICT_CHOICE
                    && outcome.pendingToken() != null) {
                outcome = coordinator.resolveConflict(
                        outcome.pendingToken(),
                        "add_separately",
                        coverCallback(covers),
                        nowMs);
            }

            if (outcome.status() == ImportEvaluationOutcome.Status.IMPORTED && outcome.book() != null) {
                return new ReceivedBookImportOutcome(
                        true,
                        "imported",
                        outcome.book().bookId(),
                        outcome.book().title(),
                        outcome.book().author(),
                        null);
            }
            if (outcome.status() == ImportEvaluationOutcome.Status.DUPLICATE_PRESERVED && outcome.book() != null) {
                return new ReceivedBookImportOutcome(
                        true,
                        "already_present",
                        outcome.book().bookId(),
                        outcome.book().title(),
                        outcome.book().author(),
                        null);
            }
            String errCode = outcome.errorCode() == null ? SafeErrorCode.INVALID_EPUB.name() : outcome.errorCode().name();
            return new ReceivedBookImportOutcome(false, "error", null, null, null, errCode);
        }
    }

    private final class AndroidSourceProbeAdapter implements SourceProbeAdapter {
        @Override
        public SourceProbeSignal probeAvailability(LibraryBookRecord book, UriBindingRecord binding) {
            return probeAvailabilityInternal(book, binding);
        }

        @Override
        public SourceProbeSignal probeForOpen(LibraryBookRecord book, UriBindingRecord binding) {
            return probeForOpenInternal(book, binding);
        }
    }

    private final class AndroidChangedEpubValidator implements ValidatedEpubSupplier {
        @Override
        public EpubValidationResult validateChangedSource(LibraryBookRecord book, UriBindingRecord binding) {
            Uri uri;
            try {
                uri = Uri.parse(binding.documentUri());
            } catch (RuntimeException e) {
                return EpubValidationResult.failure(SafeErrorCode.SOURCE_UNREADABLE, "The selected file could not be read.");
            }
            return validateUri(newValidator(), uri);
        }
    }

    public static void resolveOk(PluginCall call, Object value) {
        JSObject out = new JSObject();
        out.put("ok", true);
        out.put("value", value);
        call.resolve(out);
    }

    public static void resolveError(PluginCall call, SafeErrorCode code) {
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

    private static final class AndroidImageBoundsProber implements ImageBoundsProber {
        private final HeaderImageBoundsProber header;

        AndroidImageBoundsProber(HeaderImageBoundsProber header) {
            this.header = header;
        }

        @Override
        public ImageDimensions probe(byte[] bytes, String mimeType) {
            ImageDimensions headerDims = header.probe(bytes, mimeType);
            if (headerDims == null) {
                return null;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                return null;
            }
            // Prefer BitmapFactory's bounds when available; require consistency is not necessary, but both must be sane.
            return new ImageDimensions(options.outWidth, options.outHeight);
        }
    }
}
