package org.leafreader.spike.saf;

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
 * Shared deterministic synthetic toy catalog and async read-only pipe helper for the
 * A02 SAF feasibility probe.
 *
 * <p>Hosts the fixed immutable catalog of synthetic UTF-8 documents, the bounded
 * async read-only {@link ParcelFileDescriptor} pipe factory, and the pipe writer executor
 * factory so the synthetic {@link DocumentsProvider} and the synthetic temporary
 * {@link android.content.ContentProvider} share one implementation.
 */
final class SafToyCatalog {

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

    static final String ROOT_TITLE = "Saf Probe Toy Collection";

    static final String ROOT_SUMMARY =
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

    private SafToyCatalog() {
    }

    static boolean isKnownToyDocumentId(String documentId) {
        return documentId != null && TOY_CATALOG.containsKey(documentId);
    }

    static Map<String, ToyContent> catalog() {
        return TOY_CATALOG;
    }

    static String[] resolveRootProjection(String[] projection) {
        return (projection != null && projection.length > 0) ? projection : DEFAULT_ROOT_PROJECTION;
    }

    static String[] resolveDocumentProjection(String[] projection) {
        return (projection != null && projection.length > 0) ? projection : DEFAULT_DOCUMENT_PROJECTION;
    }

    static ThreadPoolExecutor createPipeWriterExecutor(String threadPrefix) {
        final AtomicInteger threadNumber = new AtomicInteger(1);
        ThreadFactory factory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, threadPrefix + "-pipe-" + threadNumber.getAndIncrement());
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

    static ParcelFileDescriptor openToyPipe(
            ToyContent toy,
            String mode,
            CancellationSignal signal,
            ThreadPoolExecutor executor) throws FileNotFoundException {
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
            executor.execute(new Runnable() {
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

    static final class ToyContent {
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
