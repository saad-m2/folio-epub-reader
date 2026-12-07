package org.leafreader.spike.saf;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;

import org.leafreader.spike.saf.core.SafFixtureIdentity;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Disposable synthetic {@link DocumentsProvider} for the A02 SAF feasibility probe.
 *
 * <p>The provider serves a fixed catalog of deterministic UTF-8 synthetic documents
 * (small, exact cap, and over cap) over read-only, non-seekable
 * {@link ParcelFileDescriptor} pipes with unknown size ({@code COLUMN_SIZE = null}),
 * so callers must consume the stream without seeking or trusting reported lengths.
 *
 * <p>Same-UID scope note: because this provider is packaged in the same APK and Linux
 * UID as {@link SafProbeActivity}, it exercises same-UID picker selection,
 * persistable-grant observation, and pipe streaming only. It does not prove cross-UID
 * grant enforcement or grant recovery.
 */
public final class SafDocumentsProvider extends DocumentsProvider {

    static final String AUTHORITY = SafFixtureIdentity.AUTHORITY;

    static final String ROOT_ID = SafFixtureIdentity.ROOT_ID;

    static final String ROOT_DOCUMENT_ID = SafFixtureIdentity.ROOT_DOCUMENT_ID;

    static final String DOC_ID_SMALL = SafFixtureIdentity.DOC_ID_SMALL;

    static final String DOC_ID_EXACT = SafFixtureIdentity.DOC_ID_EXACT;

    static final String DOC_ID_OVER = SafFixtureIdentity.DOC_ID_OVER;

    static final String DOCUMENTS_MIME_TYPE = SafFixtureIdentity.DOCUMENTS_MIME_TYPE;

    static final int BUFFER_SIZE = SafFixtureIdentity.BUFFER_SIZE;

    static final long MAX_READ_BYTES = SafFixtureIdentity.MAX_READ_BYTES;

    static final int OVER_CAP_EXTRA_BYTES = SafFixtureIdentity.OVER_CAP_EXTRA_BYTES;

    private static final int PIPE_WRITER_MAX_THREADS = 2;

    private static final int PIPE_WRITER_QUEUE_CAPACITY = 8;

    private static final String ROOT_TITLE = "Saf Probe Toy Collection";

    private static final String ROOT_SUMMARY =
        "Synthetic SAF probe collection; no real books are served.";

    private static final String[] DEFAULT_ROOT_PROJECTION = {
        DocumentsContract.Root.COLUMN_ROOT_ID,
        DocumentsContract.Root.COLUMN_DOCUMENT_ID,
        DocumentsContract.Root.COLUMN_TITLE,
        DocumentsContract.Root.COLUMN_SUMMARY,
        DocumentsContract.Root.COLUMN_FLAGS,
        DocumentsContract.Root.COLUMN_MIME_TYPES,
        DocumentsContract.Root.COLUMN_ICON,
    };

    private static final String[] DEFAULT_DOCUMENT_PROJECTION = {
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        DocumentsContract.Document.COLUMN_FLAGS,
    };

    private static final Map<String, ToyContent> TOY_CATALOG = buildCatalog();

    private final ThreadPoolExecutor pipeWriterExecutor = createPipeWriterExecutor();

    static boolean isKnownToyDocumentId(String documentId) {
        return documentId != null && TOY_CATALOG.containsKey(documentId);
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public void shutdown() {
        pipeWriterExecutor.shutdownNow();
        super.shutdown();
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor roots = new MatrixCursor(resolveRootProjection(projection));
        MatrixCursor.RowBuilder row = roots.newRow();
        row.add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID);
        row.add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_DOCUMENT_ID);
        row.add(DocumentsContract.Root.COLUMN_TITLE, ROOT_TITLE);
        row.add(DocumentsContract.Root.COLUMN_SUMMARY, ROOT_SUMMARY);
        row.add(DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.FLAG_LOCAL_ONLY);
        row.add(DocumentsContract.Root.COLUMN_MIME_TYPES, DOCUMENTS_MIME_TYPE);
        row.add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher);
        return roots;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        if (!ROOT_DOCUMENT_ID.equals(parentDocumentId)) {
            throw new FileNotFoundException("Unknown synthetic parent document");
        }
        MatrixCursor children = new MatrixCursor(resolveDocumentProjection(projection));
        for (ToyContent toy : TOY_CATALOG.values()) {
            addToyDocumentRow(children, toy);
        }
        return children;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        if (documentId == null) {
            throw new FileNotFoundException("Missing synthetic document ID");
        }
        MatrixCursor documents = new MatrixCursor(resolveDocumentProjection(projection));
        if (ROOT_DOCUMENT_ID.equals(documentId)) {
            MatrixCursor.RowBuilder row = documents.newRow();
            row.add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, ROOT_DOCUMENT_ID);
            row.add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, ROOT_TITLE);
            row.add(DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.MIME_TYPE_DIR);
            row.add(DocumentsContract.Document.COLUMN_SIZE, null);
            row.add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, null);
            row.add(DocumentsContract.Document.COLUMN_FLAGS, 0);
            return documents;
        }
        ToyContent toy = TOY_CATALOG.get(documentId);
        if (toy == null) {
            throw new FileNotFoundException("Unknown synthetic document");
        }
        addToyDocumentRow(documents, toy);
        return documents;
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        ToyContent toy = documentId != null ? TOY_CATALOG.get(documentId) : null;
        if (toy == null) {
            throw new FileNotFoundException("Unknown synthetic document");
        }
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("Unsupported open mode; read-only required");
        }
        if (signal != null && signal.isCanceled()) {
            throw new OperationCanceledException();
        }

        final ParcelFileDescriptor readSide;
        final ParcelFileDescriptor writeSide;
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            readSide = pipe[0];
            writeSide = pipe[1];
        } catch (IOException pipeException) {
            throw new FileNotFoundException("Failed to create synthetic pipe");
        }

        final AtomicBoolean writeClosed = new AtomicBoolean(false);
        if (signal != null) {
            signal.setOnCancelListener(new CancellationSignal.OnCancelListener() {
                @Override
                public void onCancel() {
                    closeOnce(writeSide, writeClosed);
                }
            });
        }

        try {
            pipeWriterExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try (ParcelFileDescriptor.AutoCloseOutputStream out =
                             new ParcelFileDescriptor.AutoCloseOutputStream(writeSide)) {
                        byte[] content = toy.content;
                        int offset = 0;
                        while (offset < content.length) {
                            if ((signal != null && signal.isCanceled())
                                    || Thread.currentThread().isInterrupted()) {
                                break;
                            }
                            int chunk = Math.min(BUFFER_SIZE, content.length - offset);
                            out.write(content, offset, chunk);
                            offset += chunk;
                        }
                        out.flush();
                        writeClosed.set(true);
                    } catch (IOException ignored) {
                        // Expected when reader stops at MAX_READ_BYTES cap or cancels.
                    } finally {
                        closeOnce(writeSide, writeClosed);
                    }
                }
            });
        } catch (RejectedExecutionException rejected) {
            closeOnce(writeSide, writeClosed);
            closeQuietly(readSide);
            throw new FileNotFoundException("Synthetic pipe writer capacity exceeded");
        }

        return readSide;
    }

    @Override
    public Bundle getDocumentMetadata(String documentId) throws FileNotFoundException {
        if (documentId == null) {
            throw new FileNotFoundException("Missing synthetic document ID");
        }
        if (ROOT_DOCUMENT_ID.equals(documentId)) {
            return null;
        }
        ToyContent toy = TOY_CATALOG.get(documentId);
        if (toy == null) {
            throw new FileNotFoundException("Unknown synthetic document");
        }
        Bundle metadata = new Bundle();
        metadata.putString("display_name", toy.displayName);
        metadata.putString("mime_type", DOCUMENTS_MIME_TYPE);
        // Size is intentionally absent: callers must handle unknown-size pipe streams.
        return metadata;
    }

    private static void addToyDocumentRow(MatrixCursor cursor, ToyContent toy) {
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, toy.documentId);
        row.add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, toy.displayName);
        row.add(DocumentsContract.Document.COLUMN_MIME_TYPE, DOCUMENTS_MIME_TYPE);
        row.add(DocumentsContract.Document.COLUMN_SIZE, null);
        row.add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, null);
        row.add(DocumentsContract.Document.COLUMN_FLAGS, 0);
    }

    private static String[] resolveRootProjection(String[] projection) {
        return (projection != null && projection.length > 0) ? projection : DEFAULT_ROOT_PROJECTION;
    }

    private static String[] resolveDocumentProjection(String[] projection) {
        return (projection != null && projection.length > 0) ? projection : DEFAULT_DOCUMENT_PROJECTION;
    }

    private static void closeOnce(ParcelFileDescriptor pfd, AtomicBoolean closed) {
        if (closed.compareAndSet(false, true)) {
            closeQuietly(pfd);
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (IOException ignored) {
                // Best-effort FD cleanup.
            }
        }
    }

    private static ThreadPoolExecutor createPipeWriterExecutor() {
        final AtomicInteger threadNumber = new AtomicInteger(1);
        ThreadFactory factory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "saf-probe-pipe-" + threadNumber.getAndIncrement());
                thread.setDaemon(true);
                return thread;
            }
        };
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
            PIPE_WRITER_MAX_THREADS,
            PIPE_WRITER_MAX_THREADS,
            30L,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(PIPE_WRITER_QUEUE_CAPACITY),
            factory,
            new ThreadPoolExecutor.AbortPolicy()
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static Map<String, ToyContent> buildCatalog() {
        Map<String, ToyContent> map = new LinkedHashMap<>();
        byte[] smallBytes =
            ("Saf probe toy document (small, under 64 KiB cap).\n"
                + "Fixed UTF-8 synthetic payload only; not a real book.\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] exactBytes = buildFixedUtf8Payload(
            "Saf probe toy document (exact 64 KiB cap).\n",
            (int) MAX_READ_BYTES
        );
        byte[] overBytes = buildFixedUtf8Payload(
            "Saf probe toy document (over 64 KiB cap).\n",
            (int) MAX_READ_BYTES + OVER_CAP_EXTRA_BYTES
        );

        map.put(DOC_ID_SMALL, new ToyContent(DOC_ID_SMALL, "Saf Probe Toy Small.epub", smallBytes));
        map.put(DOC_ID_EXACT, new ToyContent(DOC_ID_EXACT, "Saf Probe Toy Exact 64KiB.epub", exactBytes));
        map.put(DOC_ID_OVER, new ToyContent(DOC_ID_OVER, "Saf Probe Toy Over 64KiB.epub", overBytes));
        return Collections.unmodifiableMap(map);
    }

    private static byte[] buildFixedUtf8Payload(String header, int exactByteLength) {
        byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);
        byte[] patternBytes = "0123456789abcdef0123456789abcdef\n".getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[exactByteLength];
        int copyHeader = Math.min(headerBytes.length, exactByteLength);
        System.arraycopy(headerBytes, 0, out, 0, copyHeader);
        int pos = copyHeader;
        while (pos < exactByteLength) {
            int remaining = exactByteLength - pos;
            int chunk = Math.min(patternBytes.length, remaining);
            System.arraycopy(patternBytes, 0, out, pos, chunk);
            pos += chunk;
        }
        return out;
    }

    private static final class ToyContent {
        final String documentId;
        final String displayName;
        final byte[] content;

        ToyContent(String documentId, String displayName, byte[] content) {
            this.documentId = documentId;
            this.displayName = displayName;
            this.content = content;
        }
    }
}
