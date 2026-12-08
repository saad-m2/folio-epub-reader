package org.leafreader.spike.saf.core;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared disposable Android activity base for the A02 SAF feasibility probe.
 *
 * <p>Exercises {@link Intent#ACTION_OPEN_DOCUMENT} (single and multiple selection),
 * strict pre-validation against {@link SafFixtureIdentity}, read-only persistable
 * URI grants, bounded worker-thread pipe reads with a 1-byte exact EOF probe,
 * and (in cross-UID consumer mode) direct before-grant/post-release access probing,
 * persisted-grant reopen across process restart, and honest reporting of active
 * temporary URI grants after persisted-grant release.
 *
 * <p>In cross-UID consumer mode the shared activity also receives synthetic
 * {@link Intent#ACTION_VIEW} / {@link Intent#ACTION_SEND} temporary read-only URI grants,
 * probes them with a bounded SHA-256 content digest, and recovers access by re-picking the
 * matching original document through the synthetic provider.
 */
public abstract class BaseSafProbeActivity extends Activity {

    private static final int REQUEST_CODE_OPEN_SINGLE = 101;

    private static final int REQUEST_CODE_OPEN_MULTIPLE = 102;

    private static final int REQUEST_CODE_RECOVER_REPICK = 103;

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

    private PendingTempRecovery pendingTempRecovery;

    protected abstract boolean isCrossUidConsumer();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        Button probeDirectButton = findViewById(R.id.btn_probe_direct);
        Button pickSingleButton = findViewById(R.id.btn_pick_single);
        Button pickMultiButton = findViewById(R.id.btn_pick_multi);
        Button reopenPersistedButton = findViewById(R.id.btn_reopen_persisted);
        Button releaseGrantsButton = findViewById(R.id.btn_release_grants);
        Button sendTempViewButton = findViewById(R.id.btn_send_temp_view);
        Button sendTempSendButton = findViewById(R.id.btn_send_temp_send);
        Button probeTempButton = findViewById(R.id.btn_probe_temp);
        Button recoverRepickButton = findViewById(R.id.btn_recover_repick);
        statusText = findViewById(R.id.tv_status);

        if (isCrossUidConsumer()) {
            probeDirectButton.setVisibility(View.VISIBLE);
            reopenPersistedButton.setVisibility(View.VISIBLE);
            probeTempButton.setVisibility(View.VISIBLE);
            recoverRepickButton.setVisibility(View.VISIBLE);
            probeDirectButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    probeDirectAccessAsync();
                }
            });
            reopenPersistedButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    reopenPersistedGrantsAsync();
                }
            });
            probeTempButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    probeTempAccessAsync();
                }
            });
            recoverRepickButton.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    recoverTempGrantByRepick();
                }
            });
        } else {
            probeDirectButton.setVisibility(View.GONE);
            reopenPersistedButton.setVisibility(View.GONE);
            probeTempButton.setVisibility(View.GONE);
            recoverRepickButton.setVisibility(View.GONE);
        }

        sendTempViewButton.setVisibility(isCrossUidConsumer() ? View.GONE : View.VISIBLE);
        sendTempSendButton.setVisibility(isCrossUidConsumer() ? View.GONE : View.VISIBLE);
        sendTempViewButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                sendTempViewUri();
            }
        });
        sendTempSendButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                sendTempSendUri();
            }
        });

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

        if (savedInstanceState == null && isCrossUidConsumer()) {
            handleIncomingTempIntent(getIntent());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (isCrossUidConsumer()) {
            handleIncomingTempIntent(intent);
        }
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
        intent.setType(SafFixtureIdentity.DOCUMENTS_MIME_TYPE);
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

    private void sendTempViewUri() {
        final Uri tempUri = SafFixtureIdentity.buildCanonicalTempUri(SafFixtureIdentity.DOC_ID_SMALL);
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(tempUri, SafFixtureIdentity.DOCUMENTS_MIME_TYPE);
        intent.setComponent(new ComponentName(
            SafFixtureIdentity.CONSUMER_PACKAGE,
            SafFixtureIdentity.CONSUMER_ACTIVITY_CLASS
        ));
        intent.setClipData(ClipData.newRawUri("saf-probe-temp-view", tempUri));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
            setStatusDirect("STATUS_TEMP_SENT action=VIEW");
        } catch (ActivityNotFoundException | SecurityException exception) {
            setStatusDirect("STATUS_TEMP_SEND_FAILED action=VIEW");
        }
    }

    private void sendTempSendUri() {
        final Uri tempUri = SafFixtureIdentity.buildCanonicalTempUri(SafFixtureIdentity.DOC_ID_SMALL);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setComponent(new ComponentName(
            SafFixtureIdentity.CONSUMER_PACKAGE,
            SafFixtureIdentity.CONSUMER_ACTIVITY_CLASS
        ));
        intent.setType(SafFixtureIdentity.DOCUMENTS_MIME_TYPE);
        intent.putExtra(Intent.EXTRA_STREAM, tempUri);
        intent.setClipData(ClipData.newRawUri("saf-probe-temp-send", tempUri));
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(intent);
            setStatusDirect("STATUS_TEMP_SENT action=SEND");
        } catch (ActivityNotFoundException | SecurityException exception) {
            setStatusDirect("STATUS_TEMP_SEND_FAILED action=SEND");
        }
    }

    private void probeTempAccessAsync() {
        final int runId = beginNewRun();
        final CancellationSignal signal = getCurrentCancellationSignal();
        postStatus(runId, "STATUS_WORKING");
        try {
            workerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (isRunCancelled(runId, signal)) {
                        return;
                    }
                    ContentResolver resolver = getContentResolver();
                    List<Uri> knownUris = SafFixtureIdentity.buildKnownCanonicalTempUris();
                    int persistedTemp = 0;
                    int tempActiveGrantCount = 0;
                    int readOk = 0;
                    int denied = 0;
                    int otherFailed = 0;
                    int unexplainedAccess = 0;
                    long totalBytes = 0L;

                    for (Uri uri : knownUris) {
                        if (isRunCancelled(runId, signal)) {
                            return;
                        }
                        boolean isPersisted = hasConfirmedReadOnlyPersistedPermission(resolver, uri);
                        boolean activeGrant = hasActiveReadUriGrant(uri);
                        if (isPersisted) {
                            persistedTemp++;
                        }
                        if (!isPersisted && activeGrant) {
                            tempActiveGrantCount++;
                        }
                        PipeReadResult readResult = readBoundedPipeWithEofProbe(resolver, uri, runId, signal);
                        if (readResult.outcome == ReadOutcome.CANCELLED) {
                            return;
                        }
                        if (readResult.outcome == ReadOutcome.OK) {
                            readOk++;
                            totalBytes += readResult.bytesRead;
                            // A read that succeeds without any observed grant on a
                            // non-persisted URI is surfaced as unexplained access instead of
                            // being folded into the temporary-access counter.
                            if (!isPersisted && !activeGrant) {
                                unexplainedAccess++;
                            }
                        } else if (readResult.outcome == ReadOutcome.SECURITY_DENIED) {
                            denied++;
                        } else {
                            otherFailed++;
                        }
                    }

                    if (isRunCancelled(runId, signal)) {
                        return;
                    }

                    String summary = "STATUS_TEMP_DIRECT_PROBE checked=" + knownUris.size()
                        + " persisted_temp=" + persistedTemp
                        + " active_grant=" + tempActiveGrantCount
                        + " read_ok=" + readOk
                        + " denied=" + denied
                        + " other_failed=" + otherFailed
                        + " unexplained_access=" + unexplainedAccess
                        + " bytes=" + totalBytes;
                    postStatus(runId, summary);
                }
            });
        } catch (RejectedExecutionException rejected) {
            postStatus(runId, "STATUS_WORKER_UNAVAILABLE");
        }
    }

    private void recoverTempGrantByRepick() {
        PendingTempRecovery pending;
        synchronized (cancelLock) {
            pending = pendingTempRecovery;
        }
        if (pending == null) {
            setStatusDirect("STATUS_RECOVERY_NO_PENDING");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType(SafFixtureIdentity.DOCUMENTS_MIME_TYPE);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        );
        try {
            startActivityForResult(intent, REQUEST_CODE_RECOVER_REPICK);
            setStatusDirect("STATUS_RECOVERY_PICKER_LAUNCHED action=" + pending.actionLabel);
        } catch (ActivityNotFoundException exception) {
            setStatusDirect("STATUS_PICKER_UNAVAILABLE");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE_RECOVER_REPICK) {
            handleRecoveryResult(resultCode, data);
            return;
        }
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
            if (SafFixtureIdentity.isValidSyntheticDocumentUri(this, candidate)) {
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

    private void handleRecoveryResult(int resultCode, Intent data) {
        PendingTempRecovery expectedPending;
        synchronized (cancelLock) {
            expectedPending = pendingTempRecovery;
        }
        if (expectedPending == null) {
            cancelActiveRun();
            setStatusDirect("STATUS_RECOVERY_NO_PENDING");
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            cancelActiveRun();
            setStatusDirect("STATUS_RECOVERY_CANCELLED action=" + expectedPending.actionLabel + " pending=1");
            return;
        }

        SelectionBatch selection = extractBoundedSelection(data, 1);
        if (selection.uniqueUris.isEmpty()) {
            keepPendingTempRecovery(expectedPending);
            cancelActiveRun();
            setStatusDirect("STATUS_RECOVERY_REJECTED_URI action=" + expectedPending.actionLabel + " pending=1");
            return;
        }
        final Uri pickedUri = selection.uniqueUris.iterator().next();
        if (!SafFixtureIdentity.isValidSyntheticDocumentUri(BaseSafProbeActivity.this, pickedUri)) {
            keepPendingTempRecovery(expectedPending);
            cancelActiveRun();
            setStatusDirect("STATUS_RECOVERY_REJECTED_URI action=" + expectedPending.actionLabel + " pending=1");
            return;
        }

        final int offeredFlags = data.getFlags();
        final boolean offeredRead = (offeredFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0;
        final boolean offeredPersistable =
            (offeredFlags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0;
        if (!offeredRead || !offeredPersistable) {
            keepPendingTempRecovery(expectedPending);
            cancelActiveRun();
            setStatusDirect("STATUS_RECOVERY_NOT_PERSISTABLE action=" + expectedPending.actionLabel + " pending=1");
            return;
        }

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
                    // Stream-read the re-picked original BEFORE taking any persistable grant so
                    // recovery compares content instead of trusting the freshly offered URI.
                    PipeReadResult readResult = readBoundedPipeWithEofProbe(resolver, pickedUri, runId, signal);
                    if (readResult.outcome == ReadOutcome.CANCELLED) {
                        return;
                    }
                    if (readResult.outcome != ReadOutcome.OK) {
                        postStatus(runId, "STATUS_RECOVERY_READ_FAILED action=" + expectedPending.actionLabel + " pending=1");
                        return;
                    }
                    boolean contentMatch = readResult.sha256 != null
                        && readResult.boundary != ReadBoundary.OVER_CAP
                        && readResult.bytesRead == expectedPending.byteCount
                        && MessageDigest.isEqual(readResult.sha256, expectedPending.sha256);
                    if (!contentMatch) {
                        final int persistedCount = countPersistedReadOnlySyntheticGrants(resolver);
                        postStatus(runId, "STATUS_RECOVERY_MISMATCH action=" + expectedPending.actionLabel
                            + " content_match=0 persisted=" + persistedCount
                            + " read_ok=1 boundary=" + boundaryToken(readResult.boundary)
                            + " bytes=" + readResult.bytesRead
                            + " pending=1");
                        return;
                    }
                    boolean persistedDoc = false;
                    try {
                        resolver.takePersistableUriPermission(
                            pickedUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        );
                        persistedDoc = hasConfirmedReadOnlyPersistedPermission(resolver, pickedUri);
                    } catch (SecurityException | IllegalArgumentException exception) {
                        persistedDoc = false;
                    }
                    boolean persistedTemp =
                        hasConfirmedReadOnlyPersistedPermission(resolver, expectedPending.tempUri);
                    if (!persistedDoc) {
                        postStatus(runId, "STATUS_RECOVERY_GRANT_FAILED action=" + expectedPending.actionLabel
                            + " content_match=1 persisted=0 temp_persisted=" + (persistedTemp ? 1 : 0)
                            + " pending=1");
                        return;
                    }
                    synchronized (cancelLock) {
                        if (pendingTempRecovery == expectedPending && !isRunCancelled(runId, signal)) {
                            pendingTempRecovery = null;
                        }
                    }
                    postStatus(runId, "STATUS_RECOVERY_DONE action=" + expectedPending.actionLabel
                        + " content_match=1 persisted=1 temp_persisted=" + (persistedTemp ? 1 : 0)
                        + " read_ok=1 boundary=" + boundaryToken(readResult.boundary)
                        + " bytes=" + readResult.bytesRead);
                }
            });
        } catch (RejectedExecutionException rejected) {
            postStatus(runId, "STATUS_WORKER_UNAVAILABLE");
        }
    }

    private void keepPendingTempRecovery(PendingTempRecovery pending) {
        synchronized (cancelLock) {
            pendingTempRecovery = pending;
        }
    }

    private String boundaryToken(ReadBoundary boundary) {
        if (boundary == ReadBoundary.UNDER_CAP) {
            return "UNDER_CAP";
        }
        if (boundary == ReadBoundary.EXACT_CAP) {
            return "EXACT_CAP";
        }
        return "OVER_CAP";
    }

    @SuppressWarnings("deprecation")
    private Uri extractTempUriFromIncoming(Intent intent, String action) {
        if (Intent.ACTION_VIEW.equals(action)) {
            return intent.getData();
        }
        if (Intent.ACTION_SEND.equals(action)) {
            if (Build.VERSION.SDK_INT >= 33) {
                return intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            }
            return (Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM);
        }
        return null;
    }

    private boolean hasConflictingTempClipData(Intent intent, Uri uri) {
        ClipData clipData = intent.getClipData();
        if (clipData == null) {
            return false;
        }
        if (clipData.getItemCount() != 1) {
            return true;
        }
        ClipData.Item item = clipData.getItemAt(0);
        return item == null || uri == null || !uri.equals(item.getUri());
    }

    private void handleIncomingTempIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        if (action == null || Intent.ACTION_MAIN.equals(action)) {
            return;
        }
        final String actionLabel = Intent.ACTION_VIEW.equals(action) ? "VIEW" : "SEND";
        final Uri uri = extractTempUriFromIncoming(intent, action);
        final boolean clipConflict = hasConflictingTempClipData(intent, uri);
        synchronized (cancelLock) {
            pendingTempRecovery = null;
        }
        if (uri == null) {
            cancelActiveRun();
            setStatusDirect("STATUS_INCOMING_NO_URI action=" + actionLabel);
            return;
        }
        if (clipConflict || !SafFixtureIdentity.isValidSyntheticTempUri(uri)) {
            cancelActiveRun();
            setStatusDirect("STATUS_INCOMING_REJECTED_URI action=" + actionLabel);
            return;
        }
        final int flags = intent.getFlags();
        final boolean offeredRead = (flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0;
        final boolean offeredPersistable = (flags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0;
        if (!offeredRead) {
            cancelActiveRun();
            setStatusDirect("STATUS_INCOMING_NO_READ_GRANT action=" + actionLabel
                + " offered_read=0 offered_persistable=" + (offeredPersistable ? 1 : 0)
                + " active_grant=" + (hasActiveReadUriGrant(uri) ? 1 : 0));
            return;
        }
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
                    boolean activeGrant = hasActiveReadUriGrant(uri);
                    if (offeredPersistable) {
                        try {
                            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (SecurityException | IllegalArgumentException exception) {
                            // Fail closed when a falsely persistable offer cannot be honored.
                        }
                    }
                    if (isRunCancelled(runId, signal)) {
                        return;
                    }
                    boolean persisted = hasConfirmedReadOnlyPersistedPermission(resolver, uri);
                    PipeReadResult readResult = readBoundedPipeWithEofProbe(resolver, uri, runId, signal);
                    if (readResult.outcome == ReadOutcome.CANCELLED) {
                        return;
                    }
                    if (readResult.outcome == ReadOutcome.SECURITY_DENIED) {
                        postStatus(runId, "STATUS_TEMP_GRANT_DENIED action=" + actionLabel
                            + " offered_read=1 offered_persistable=" + (offeredPersistable ? 1 : 0)
                            + " active_grant=" + (activeGrant ? 1 : 0)
                            + " persisted=" + (persisted ? 1 : 0));
                        return;
                    }
                    if (readResult.outcome == ReadOutcome.FAILED) {
                        postStatus(runId, "STATUS_TEMP_GRANT_READ_FAILED action=" + actionLabel
                            + " offered_read=1 offered_persistable=" + (offeredPersistable ? 1 : 0)
                            + " active_grant=" + (activeGrant ? 1 : 0)
                            + " persisted=" + (persisted ? 1 : 0));
                        return;
                    }
                    boolean digestReady = readResult.sha256 != null && readResult.boundary != ReadBoundary.OVER_CAP;
                    boolean needsRepick = !persisted && digestReady;
                    if (needsRepick && !isRunCancelled(runId, signal)) {
                        synchronized (cancelLock) {
                            pendingTempRecovery = new PendingTempRecovery(
                                actionLabel,
                                uri,
                                readResult.sha256,
                                readResult.bytesRead,
                                readResult.boundary
                            );
                        }
                    }
                    postStatus(runId, "STATUS_TEMP_GRANT_RECEIVED action=" + actionLabel
                        + " offered_read=1 offered_persistable=" + (offeredPersistable ? 1 : 0)
                        + " active_grant=" + (activeGrant ? 1 : 0)
                        + " persisted=" + (persisted ? 1 : 0)
                        + " read_ok=1 boundary=" + boundaryToken(readResult.boundary)
                        + " bytes=" + readResult.bytesRead
                        + " digest_ready=" + (digestReady ? 1 : 0)
                        + " needs_repick=" + (needsRepick ? 1 : 0));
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
            if (readResult.outcome == ReadOutcome.CANCELLED) {
                return;
            }
            if (readResult.outcome != ReadOutcome.OK) {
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

    private void probeDirectAccessAsync() {
        final int runId = beginNewRun();
        final CancellationSignal signal = getCurrentCancellationSignal();
        postStatus(runId, "STATUS_WORKING");
        try {
            workerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (isRunCancelled(runId, signal)) {
                        return;
                    }
                    ContentResolver resolver = getContentResolver();
                    List<Uri> knownUris = SafFixtureIdentity.buildKnownCanonicalDocumentUris();
                    int persisted = 0;
                    int tempActive = 0;
                    int readOk = 0;
                    int denied = 0;
                    int otherFailed = 0;
                    int unexplainedAccess = 0;
                    int underCap = 0;
                    int exactCap = 0;
                    int overCap = 0;
                    long totalBytes = 0L;

                    for (Uri uri : knownUris) {
                        if (isRunCancelled(runId, signal)) {
                            return;
                        }
                        boolean isPersisted = hasConfirmedReadOnlyPersistedPermission(resolver, uri);
                        boolean activeGrant = hasActiveReadUriGrant(uri);
                        if (isPersisted) {
                            persisted++;
                        }

                        // Temporary access is counted only when an active read grant was
                        // observed on a non-persisted URI; persisted entries are covered by
                        // the persisted counter and are not temporary access.
                        if (!isPersisted && activeGrant) {
                            tempActive++;
                        }

                        PipeReadResult readResult = readBoundedPipeWithEofProbe(resolver, uri, runId, signal);
                        if (readResult.outcome == ReadOutcome.CANCELLED) {
                            return;
                        }

                        if (readResult.outcome == ReadOutcome.OK) {
                            readOk++;
                            totalBytes += readResult.bytesRead;
                            if (readResult.boundary == ReadBoundary.UNDER_CAP) {
                                underCap++;
                            } else if (readResult.boundary == ReadBoundary.EXACT_CAP) {
                                exactCap++;
                            } else {
                                overCap++;
                            }
                            // A read that succeeds without any observed grant on a
                            // non-persisted URI is surfaced as unexplained access instead of
                            // being folded into the temporary-access counter.
                            if (!isPersisted && !activeGrant) {
                                unexplainedAccess++;
                            }
                        } else if (readResult.outcome == ReadOutcome.SECURITY_DENIED) {
                            denied++;
                        } else {
                            otherFailed++;
                        }
                    }

                    if (isRunCancelled(runId, signal)) {
                        return;
                    }

                    String summary = "STATUS_DIRECT_PROBE checked=" + knownUris.size()
                        + " persisted=" + persisted
                        + " temp_active=" + tempActive
                        + " read_ok=" + readOk
                        + " denied=" + denied
                        + " other_failed=" + otherFailed
                        + " unexplained_access=" + unexplainedAccess
                        + " under_cap=" + underCap
                        + " exact_cap=" + exactCap
                        + " over_cap=" + overCap
                        + " bytes=" + totalBytes;
                    postStatus(runId, summary);
                }
            });
        } catch (RejectedExecutionException rejected) {
            postStatus(runId, "STATUS_WORKER_UNAVAILABLE");
        }
    }

    private void reopenPersistedGrantsAsync() {
        final int runId = beginNewRun();
        final CancellationSignal signal = getCurrentCancellationSignal();
        postStatus(runId, "STATUS_WORKING");
        try {
            workerExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    if (isRunCancelled(runId, signal)) {
                        return;
                    }
                    ContentResolver resolver = getContentResolver();
                    List<UriPermission> persistedList = resolver.getPersistedUriPermissions();
                    Set<Uri> validPersistedUris = new LinkedHashSet<>();
                    int skipped = 0;
                    for (UriPermission permission : persistedList) {
                        if (isRunCancelled(runId, signal)) {
                            return;
                        }
                        Uri uri = permission != null ? permission.getUri() : null;
                        if (!SafFixtureIdentity.isValidSyntheticDocumentUri(BaseSafProbeActivity.this, uri)
                                || !permission.isReadPermission()
                                || permission.isWritePermission()) {
                            skipped++;
                            continue;
                        }
                        validPersistedUris.add(uri);
                    }

                    int tempActive = countActiveTemporarySyntheticGrants(resolver);
                    if (validPersistedUris.isEmpty()) {
                        postStatus(
                            runId,
                            "STATUS_REOPEN_NO_GRANTS persisted=0"
                                + " temp_active=" + tempActive
                                + " skipped=" + skipped
                        );
                        return;
                    }

                    int readOk = 0;
                    int denied = 0;
                    int readFailed = 0;
                    int underCap = 0;
                    int exactCap = 0;
                    int overCap = 0;
                    long totalBytes = 0L;

                    for (Uri uri : validPersistedUris) {
                        if (isRunCancelled(runId, signal)) {
                            return;
                        }
                        PipeReadResult readResult = readBoundedPipeWithEofProbe(resolver, uri, runId, signal);
                        if (readResult.outcome == ReadOutcome.CANCELLED) {
                            return;
                        }
                        if (readResult.outcome == ReadOutcome.OK) {
                            readOk++;
                            totalBytes += readResult.bytesRead;
                            if (readResult.boundary == ReadBoundary.UNDER_CAP) {
                                underCap++;
                            } else if (readResult.boundary == ReadBoundary.EXACT_CAP) {
                                exactCap++;
                            } else {
                                overCap++;
                            }
                        } else if (readResult.outcome == ReadOutcome.SECURITY_DENIED) {
                            denied++;
                        } else {
                            readFailed++;
                        }
                    }

                    if (isRunCancelled(runId, signal)) {
                        return;
                    }

                    String summary = "STATUS_REOPEN_DONE persisted=" + validPersistedUris.size()
                        + " temp_active=" + tempActive
                        + " skipped=" + skipped
                        + " read_ok=" + readOk
                        + " denied=" + denied
                        + " read_failed=" + readFailed
                        + " under_cap=" + underCap
                        + " exact_cap=" + exactCap
                        + " over_cap=" + overCap
                        + " bytes=" + totalBytes;
                    postStatus(runId, summary);
                }
            });
        } catch (RejectedExecutionException rejected) {
            postStatus(runId, "STATUS_WORKER_UNAVAILABLE");
        }
    }

    private PipeReadResult readBoundedPipeWithEofProbe(
            ContentResolver resolver,
            Uri uri,
            int runId,
            CancellationSignal signal) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException algorithmException) {
            return PipeReadResult.failed();
        }
        try (ParcelFileDescriptor pfd = resolver.openFileDescriptor(uri, "r", signal)) {
            if (pfd == null) {
                return PipeReadResult.failed();
            }
            try (ParcelFileDescriptor.AutoCloseInputStream inputStream =
                     new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                byte[] buffer = new byte[SafFixtureIdentity.BUFFER_SIZE];
                long docBytes = 0L;
                boolean hitEofBeforeCap = false;
                while (docBytes < SafFixtureIdentity.MAX_READ_BYTES) {
                    if (isRunCancelled(runId, signal)) {
                        return PipeReadResult.cancelledResult();
                    }
                    int toRead = (int) Math.min(
                        buffer.length,
                        SafFixtureIdentity.MAX_READ_BYTES - docBytes
                    );
                    int read = inputStream.read(buffer, 0, toRead);
                    if (read == -1) {
                        hitEofBeforeCap = true;
                        break;
                    }
                    docBytes += read;
                    digest.update(buffer, 0, read);
                }

                if (hitEofBeforeCap) {
                    return PipeReadResult.success(docBytes, ReadBoundary.UNDER_CAP, digest.digest());
                }

                if (isRunCancelled(runId, signal)) {
                    return PipeReadResult.cancelledResult();
                }

                // One-byte exact EOF probe at MAX_READ_BYTES boundary.
                int probeByte = inputStream.read();
                if (probeByte == -1) {
                    return PipeReadResult.success(docBytes, ReadBoundary.EXACT_CAP, digest.digest());
                }
                return PipeReadResult.success(docBytes, ReadBoundary.OVER_CAP, null);
            }
        } catch (OperationCanceledException cancelled) {
            return PipeReadResult.cancelledResult();
        } catch (SecurityException denied) {
            return PipeReadResult.securityDenied();
        } catch (IOException | IllegalArgumentException exception) {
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
                        if (!SafFixtureIdentity.isValidSyntheticDocumentUri(BaseSafProbeActivity.this, uri)) {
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

                    if (isRunCancelled(runId, signal)) {
                        return;
                    }

                    if (isCrossUidConsumer()) {
                        int persistedRemaining = countPersistedReadOnlySyntheticGrants(resolver);
                        int tempActive = countActiveTemporarySyntheticGrants(resolver);
                        postStatus(
                            runId,
                            "STATUS_GRANTS_RELEASED released=" + released
                                + " persisted_remaining=" + persistedRemaining
                                + " temp_active=" + tempActive
                                + " skipped=" + skipped
                                + " failed=" + failed
                        );
                    } else {
                        postStatus(
                            runId,
                            "STATUS_GRANTS_RELEASED released=" + released
                                + " skipped=" + skipped
                                + " failed=" + failed
                        );
                    }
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

    private int countPersistedReadOnlySyntheticGrants(ContentResolver resolver) {
        Set<Uri> persisted = new LinkedHashSet<>();
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            Uri uri = permission != null ? permission.getUri() : null;
            if (SafFixtureIdentity.isValidSyntheticDocumentUri(this, uri)
                    && permission.isReadPermission()
                    && !permission.isWritePermission()) {
                persisted.add(uri);
            }
        }
        return persisted.size();
    }

    private boolean hasActiveReadUriGrant(Uri uri) {
        return checkUriPermission(
            uri,
            Process.myPid(),
            Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        ) == PackageManager.PERMISSION_GRANTED;
    }

    private int countActiveTemporarySyntheticGrants(ContentResolver resolver) {
        int tempActive = 0;
        for (Uri uri : SafFixtureIdentity.buildKnownCanonicalDocumentUris()) {
            if (hasConfirmedReadOnlyPersistedPermission(resolver, uri)) {
                continue;
            }
            if (hasActiveReadUriGrant(uri)) {
                tempActive++;
            }
        }
        return tempActive;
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

    private enum ReadOutcome {
        OK,
        CANCELLED,
        SECURITY_DENIED,
        FAILED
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

    private static final class PendingTempRecovery {
        final String actionLabel;
        final Uri tempUri;
        final byte[] sha256;
        final long byteCount;
        final ReadBoundary boundary;

        private PendingTempRecovery(
                String actionLabel,
                Uri tempUri,
                byte[] sha256,
                long byteCount,
                ReadBoundary boundary) {
            this.actionLabel = actionLabel;
            this.tempUri = tempUri;
            this.sha256 = sha256;
            this.byteCount = byteCount;
            this.boundary = boundary;
        }
    }

    private static final class PipeReadResult {
        final ReadOutcome outcome;
        final long bytesRead;
        final ReadBoundary boundary;
        final byte[] sha256;

        private PipeReadResult(ReadOutcome outcome, long bytesRead, ReadBoundary boundary, byte[] sha256) {
            this.outcome = outcome;
            this.bytesRead = bytesRead;
            this.boundary = boundary;
            this.sha256 = sha256;
        }

        static PipeReadResult success(long bytesRead, ReadBoundary boundary, byte[] sha256) {
            return new PipeReadResult(ReadOutcome.OK, bytesRead, boundary, sha256);
        }

        static PipeReadResult securityDenied() {
            return new PipeReadResult(ReadOutcome.SECURITY_DENIED, 0L, ReadBoundary.UNDER_CAP, null);
        }

        static PipeReadResult failed() {
            return new PipeReadResult(ReadOutcome.FAILED, 0L, ReadBoundary.UNDER_CAP, null);
        }

        static PipeReadResult cancelledResult() {
            return new PipeReadResult(ReadOutcome.CANCELLED, 0L, ReadBoundary.UNDER_CAP, null);
        }
    }
}
