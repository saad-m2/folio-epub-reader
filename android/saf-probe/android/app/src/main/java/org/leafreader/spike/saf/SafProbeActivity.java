package org.leafreader.spike.saf;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal disposable Android activity for the A02 SAF feasibility probe.
 *
 * <p>Launches the system {@link Intent#ACTION_OPEN_DOCUMENT} picker (single and
 * multiple selection), validates results strictly against the known synthetic
 * provider authority and toy document URIs before any grant or read, takes a
 * read-only persistable URI grant only when read and persistable flags are
 * offered and confirms the resulting read-only {@link UriPermission}, and reads
 * through the provider's capped pipe stream on a worker thread with a 1-byte
 * exact EOF probe.
 *
 * <p>Same-UID scope note: because {@link SafDocumentsProvider} and this activity
 * share the same APK and Linux UID ({@code org.leafreader.spike.saf}), this
 * harness provides same-UID proof of picker selection, persistable-grant
 * observation, and read-only pipe streaming only. It does not prove cross-UID
 * grant enforcement, revocation, or recovery.
 */
public final class SafProbeActivity extends Activity {

    private static final int REQUEST_CODE_OPEN_SINGLE = 101;

    private static final int REQUEST_CODE_OPEN_MULTIPLE = 102;

    private static final int MAX_MULTI_SELECTION = 8;

    private final ExecutorService workerExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "saf-probe-io");
            thread.setDaemon(true);
            return thread;
        }
    });

    private final AtomicBoolean destroyed = new AtomicBoolean(false);

    private final AtomicInteger activeRunId = new AtomicInteger(0);

    private final Object cancelLock = new Object();

    private CancellationSignal activeCancellation;

    private TextView statusText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        Button pickSingleButton = findViewById(R.id.btn_pick_single);
        Button pickMultiButton = findViewById(R.id.btn_pick_multi);
        Button releaseGrantsButton = findViewById(R.id.btn_release_grants);
        statusText = findViewById(R.id.tv_status);

        pickSingleButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                launchDocumentPicker(false);
            }
        });
        pickMultiButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                launchDocumentPicker(true);
            }
        });
        releaseGrantsButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                releaseDiagnosticGrantsAsync();
            }
        });
    }

    @Override
    protected void onDestroy() {
        destroyed.set(true);
        cancelActiveRun();
        workerExecutor.shutdownNow();
        super.onDestroy();
    }

    private void launchDocumentPicker(boolean allowMultiple) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType(SafDocumentsProvider.DOCUMENTS_MIME_TYPE);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        );
        if (allowMultiple) {
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        try {
            if (allowMultiple) {
                startActivityForResult(intent, REQUEST_CODE_OPEN_MULTIPLE);
            } else {
                startActivityForResult(intent, REQUEST_CODE_OPEN_SINGLE);
            }
            setStatusDirect("STATUS_PICKER_LAUNCHED");
        } catch (ActivityNotFoundException exception) {
            setStatusDirect("STATUS_PICKER_UNAVAILABLE");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_CODE_OPEN_SINGLE && requestCode != REQUEST_CODE_OPEN_MULTIPLE) {
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            cancelActiveRun();
            setStatusDirect("STATUS_CANCELLED");
            return;
        }

        final int maxAllowed = (requestCode == REQUEST_CODE_OPEN_SINGLE) ? 1 : MAX_MULTI_SELECTION;
        SelectionBatch selection = extractBoundedSelection(data, maxAllowed);
        if (selection.uniqueUris.isEmpty()) {
            cancelActiveRun();
            setStatusDirect("STATUS_NO_URI");
            return;
        }

        // Strict pre-validation before any grant or read attempt.
        final List<Uri> validUris = new ArrayList<>();
        int rejectedCount = 0;
        for (Uri candidate : selection.uniqueUris) {
            if (isValidSyntheticDocumentUri(candidate)) {
                validUris.add(candidate);
            } else {
                rejectedCount++;
            }
        }
        if (validUris.isEmpty()) {
            cancelActiveRun();
            setStatusDirect(
                "STATUS_REJECTED_URI raw=" + selection.rawCount
                    + " rejected=" + rejectedCount
                    + " capped=" + selection.cappedCount
            );
            return;
        }

        final int offeredFlags = data.getFlags();
        final boolean offeredRead = (offeredFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0;
        final boolean offeredPersistable =
            (offeredFlags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0;

        if (!offeredRead) {
            cancelActiveRun();
            setStatusDirect(
                "STATUS_NO_READ_GRANT raw=" + selection.rawCount
                    + " valid=" + validUris.size()
                    + " rejected=" + rejectedCount
                    + " capped=" + selection.cappedCount
            );
            return;
        }

        final int runId = beginNewRun();
        final CancellationSignal signal = getCurrentCancellationSignal();
        final int finalRawCount = selection.rawCount;
        final int finalRejectedCount = rejectedCount;
        final int finalCappedCount = selection.cappedCount;

        postStatus(
            runId,
            "STATUS_WORKING valid=" + validUris.size()
                + " rejected=" + finalRejectedCount
                + " capped=" + finalCappedCount
        );

        try {
            workerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    processValidatedSelection(
                        runId,
                        signal,
                        validUris,
                        offeredRead,
                        offeredPersistable,
                        finalRawCount,
                        finalRejectedCount,
                        finalCappedCount
                    );
                }
            });
        } catch (RejectedExecutionException rejected) {
            postStatus(runId, "STATUS_WORKER_UNAVAILABLE");
        }
    }

    private void processValidatedSelection(
            int runId,
            CancellationSignal signal,
            List<Uri> validUris,
            boolean offeredRead,
            boolean offeredPersistable,
            int rawCount,
            int rejectedCount,
            int cappedCount) {
        ContentResolver resolver = getContentResolver();
        int persistedConfirmed = 0;
        int persistNotOffered = 0;
        int grantFailed = 0;
        int readOk = 0;
        int readFailed = 0;
        int underCap = 0;
        int exactCap = 0;
        int overCap = 0;
        long totalBytes = 0L;

        for (Uri uri : validUris) {
            if (isRunCancelled(runId, signal)) {
                return;
            }

            if (offeredRead && offeredPersistable) {
                boolean takeSucceeded = false;
                try {
                    resolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    );
                    takeSucceeded = true;
                } catch (SecurityException | IllegalArgumentException exception) {
                    grantFailed++;
                }
                if (takeSucceeded) {
                    if (hasConfirmedReadOnlyPersistedPermission(resolver, uri)) {
                        persistedConfirmed++;
                    } else {
                        grantFailed++;
                    }
                }
            } else {
                persistNotOffered++;
            }

            if (isRunCancelled(runId, signal)) {
                return;
            }

            PipeReadResult readResult = readBoundedPipeWithEofProbe(resolver, uri, runId, signal);
            if (readResult.cancelled) {
                return;
            }
            if (!readResult.ok) {
                readFailed++;
                continue;
            }

            readOk++;
            totalBytes += readResult.bytesRead;
            if (readResult.boundary == ReadBoundary.UNDER_CAP) {
                underCap++;
            } else if (readResult.boundary == ReadBoundary.EXACT_CAP) {
                exactCap++;
            } else {
                overCap++;
            }
        }

        if (isRunCancelled(runId, signal)) {
            return;
        }

        String summary = "STATUS_DONE raw=" + rawCount
            + " valid=" + validUris.size()
            + " rejected=" + rejectedCount
            + " capped=" + cappedCount
            + " persisted=" + persistedConfirmed
            + " persist_unoffered=" + persistNotOffered
            + " grant_failed=" + grantFailed
            + " read_ok=" + readOk
            + " read_failed=" + readFailed
            + " under_cap=" + underCap
            + " exact_cap=" + exactCap
            + " over_cap=" + overCap
            + " bytes=" + totalBytes;
        postStatus(runId, summary);
    }

    private PipeReadResult readBoundedPipeWithEofProbe(
            ContentResolver resolver,
            Uri uri,
            int runId,
            CancellationSignal signal) {
        try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r", signal)) {
            if (pfd == null) {
                return PipeReadResult.failed();
            }
            try (ParcelFileDescriptor.AutoCloseInputStream inputStream =
                     new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                byte[] buffer = new byte[SafDocumentsProvider.BUFFER_SIZE];
                long docBytes = 0L;
                boolean hitEofBeforeCap = false;
                while (docBytes < SafDocumentsProvider.MAX_READ_BYTES) {
                    if (isRunCancelled(runId, signal)) {
                        return PipeReadResult.cancelledResult();
                    }
                    int toRead = (int) Math.min(
                        buffer.length,
                        SafDocumentsProvider.MAX_READ_BYTES - docBytes
                    );
                    int read = inputStream.read(buffer, 0, toRead);
                    if (read == -1) {
                        hitEofBeforeCap = true;
                        break;
                    }
                    docBytes += read;
                }

                if (hitEofBeforeCap) {
                    return PipeReadResult.success(docBytes, ReadBoundary.UNDER_CAP);
                }

                if (isRunCancelled(runId, signal)) {
                    return PipeReadResult.cancelledResult();
                }

                // One-byte exact EOF probe at MAX_READ_BYTES boundary.
                int probeByte = inputStream.read();
                if (probeByte == -1) {
                    return PipeReadResult.success(docBytes, ReadBoundary.EXACT_CAP);
                }
                return PipeReadResult.success(docBytes, ReadBoundary.OVER_CAP);
            }
        } catch (OperationCanceledException cancelled) {
            return PipeReadResult.cancelledResult();
        } catch (IOException | SecurityException | IllegalArgumentException exception) {
            return PipeReadResult.failed();
        }
    }

    private void releaseDiagnosticGrantsAsync() {
        final int runId = beginNewRun();
        final CancellationSignal signal = getCurrentCancellationSignal();
        try {
            workerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (isRunCancelled(runId, signal)) {
                        return;
                    }
                    ContentResolver resolver = getContentResolver();
                    List<UriPermission> persisted = resolver.getPersistedUriPermissions();
                    int released = 0;
                    int skipped = 0;
                    int failed = 0;
                    for (UriPermission permission : persisted) {
                        if (isRunCancelled(runId, signal)) {
                            return;
                        }
                        Uri uri = permission != null ? permission.getUri() : null;
                        if (!isValidSyntheticDocumentUri(uri)) {
                            skipped++;
                            continue;
                        }
                        if (!permission.isReadPermission()) {
                            skipped++;
                            continue;
                        }
                        try {
                            resolver.releasePersistableUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            );
                            released++;
                        } catch (SecurityException | IllegalArgumentException exception) {
                            failed++;
                        }
                    }
                    postStatus(
                        runId,
                        "STATUS_GRANTS_RELEASED released=" + released
                            + " skipped=" + skipped
                            + " failed=" + failed
                    );
                }
            });
        } catch (RejectedExecutionException rejected) {
            postStatus(runId, "STATUS_WORKER_UNAVAILABLE");
        }
    }

    private SelectionBatch extractBoundedSelection(Intent data, int maxAllowed) {
        LinkedHashSet<Uri> uniqueUris = new LinkedHashSet<>();
        int rawCount = 0;
        int cappedCount = 0;

        ClipData clipData = data.getClipData();
        if (clipData != null && clipData.getItemCount() > 0) {
            int itemCount = clipData.getItemCount();
            for (int i = 0; i < itemCount; i++) {
                ClipData.Item item = clipData.getItemAt(i);
                Uri itemUri = item != null ? item.getUri() : null;
                if (itemUri == null) {
                    continue;
                }
                rawCount++;
                if (uniqueUris.contains(itemUri)) {
                    continue;
                }
                if (uniqueUris.size() >= maxAllowed) {
                    cappedCount++;
                    continue;
                }
                uniqueUris.add(itemUri);
            }
        }

        if (rawCount == 0) {
            Uri singleUri = data.getData();
            if (singleUri != null) {
                rawCount = 1;
                if (maxAllowed >= 1) {
                    uniqueUris.add(singleUri);
                } else {
                    cappedCount = 1;
                }
            }
        }

        return new SelectionBatch(uniqueUris, rawCount, cappedCount);
    }

    private boolean isValidSyntheticDocumentUri(Uri uri) {
        if (uri == null) {
            return false;
        }
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            return false;
        }
        if (!SafDocumentsProvider.AUTHORITY.equals(uri.getAuthority())) {
            return false;
        }
        if (!DocumentsContract.isDocumentUri(this, uri)) {
            return false;
        }
        String documentId;
        try {
            documentId = DocumentsContract.getDocumentId(uri);
        } catch (IllegalArgumentException exception) {
            return false;
        }
        if (!SafDocumentsProvider.isKnownToyDocumentId(documentId)) {
            return false;
        }
        Uri canonical = DocumentsContract.buildDocumentUri(SafDocumentsProvider.AUTHORITY, documentId);
        return uri.equals(canonical);
    }

    private boolean hasConfirmedReadOnlyPersistedPermission(ContentResolver resolver, Uri uri) {
        List<UriPermission> permissions = resolver.getPersistedUriPermissions();
        for (UriPermission permission : permissions) {
            if (permission != null
                    && uri.equals(permission.getUri())
                    && permission.isReadPermission()
                    && !permission.isWritePermission()) {
                return true;
            }
        }
        return false;
    }

    private int beginNewRun() {
        synchronized (cancelLock) {
            if (activeCancellation != null) {
                activeCancellation.cancel();
            }
            activeCancellation = new CancellationSignal();
            return activeRunId.incrementAndGet();
        }
    }

    private CancellationSignal getCurrentCancellationSignal() {
        synchronized (cancelLock) {
            return activeCancellation;
        }
    }

    private void cancelActiveRun() {
        synchronized (cancelLock) {
            activeRunId.incrementAndGet();
            if (activeCancellation != null) {
                activeCancellation.cancel();
                activeCancellation = null;
            }
        }
    }

    private boolean isRunCancelled(int runId, CancellationSignal signal) {
        return destroyed.get()
            || runId != activeRunId.get()
            || (signal != null && signal.isCanceled())
            || Thread.currentThread().isInterrupted();
    }

    private void setStatusDirect(String status) {
        if (!destroyed.get() && !isFinishing() && !isDestroyed() && statusText != null) {
            statusText.setText(status);
        }
    }

    private void postStatus(final int runId, final String status) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!destroyed.get()
                        && !isFinishing()
                        && !isDestroyed()
                        && runId == activeRunId.get()
                        && statusText != null) {
                    statusText.setText(status);
                }
            }
        });
    }

    private enum ReadBoundary {
        UNDER_CAP,
        EXACT_CAP,
        OVER_CAP
    }

    private static final class SelectionBatch {
        final LinkedHashSet<Uri> uniqueUris;
        final int rawCount;
        final int cappedCount;

        SelectionBatch(LinkedHashSet<Uri> uniqueUris, int rawCount, int cappedCount) {
            this.uniqueUris = uniqueUris;
            this.rawCount = rawCount;
            this.cappedCount = cappedCount;
        }
    }

    private static final class PipeReadResult {
        final boolean ok;
        final boolean cancelled;
        final long bytesRead;
        final ReadBoundary boundary;

        private PipeReadResult(boolean ok, boolean cancelled, long bytesRead, ReadBoundary boundary) {
            this.ok = ok;
            this.cancelled = cancelled;
            this.bytesRead = bytesRead;
            this.boundary = boundary;
        }

        static PipeReadResult success(long bytesRead, ReadBoundary boundary) {
            return new PipeReadResult(true, false, bytesRead, boundary);
        }

        static PipeReadResult failed() {
            return new PipeReadResult(false, false, 0L, ReadBoundary.UNDER_CAP);
        }

        static PipeReadResult cancelledResult() {
            return new PipeReadResult(false, true, 0L, ReadBoundary.UNDER_CAP);
        }
    }
}
