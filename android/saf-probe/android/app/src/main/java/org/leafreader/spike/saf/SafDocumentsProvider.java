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
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Disposable synthetic {@link DocumentsProvider} for the A02 SAF feasibility probe.
 *
 * <p>The provider serves a fixed catalog of deterministic UTF-8 synthetic documents
 * (small, exact cap, and over cap) over read-only, non-seekable
 * {@link ParcelFileDescriptor} pipes with unknown size ({@code COLUMN_SIZE = null}),
 * so callers must consume the stream without seeking or trusting reported lengths.
 *
 * <p>Same-UID scope note: because this provider is packaged in the same APK and Linux
 * UID as {@link org.leafreader.spike.saf.SafProbeActivity}, it exercises same-UID picker selection,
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

    private final ThreadPoolExecutor pipeWriterExecutor = SafToyCatalog.createPipeWriterExecutor("saf-probe");

    static boolean isKnownToyDocumentId(String documentId) {
        return SafToyCatalog.isKnownToyDocumentId(documentId);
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
        MatrixCursor roots = new MatrixCursor(SafToyCatalog.resolveRootProjection(projection));
        MatrixCursor.RowBuilder row = roots.newRow();
        row.add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID);
        row.add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_DOCUMENT_ID);
        row.add(DocumentsContract.Root.COLUMN_TITLE, SafToyCatalog.ROOT_TITLE);
        row.add(DocumentsContract.Root.COLUMN_SUMMARY, SafToyCatalog.ROOT_SUMMARY);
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
        MatrixCursor children = new MatrixCursor(SafToyCatalog.resolveDocumentProjection(projection));
        for (SafToyCatalog.ToyContent toy : SafToyCatalog.catalog().values()) {
            addToyDocumentRow(children, toy);
        }
        return children;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        if (documentId == null) {
            throw new FileNotFoundException("Missing synthetic document ID");
        }
        MatrixCursor documents = new MatrixCursor(SafToyCatalog.resolveDocumentProjection(projection));
        if (ROOT_DOCUMENT_ID.equals(documentId)) {
            MatrixCursor.RowBuilder row = documents.newRow();
            row.add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, ROOT_DOCUMENT_ID);
            row.add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, SafToyCatalog.ROOT_TITLE);
            row.add(DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.MIME_TYPE_DIR);
            row.add(DocumentsContract.Document.COLUMN_SIZE, null);
            row.add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, null);
            row.add(DocumentsContract.Document.COLUMN_FLAGS, 0);
            return documents;
        }
        SafToyCatalog.ToyContent toy = SafToyCatalog.catalog().get(documentId);
        if (toy == null) {
            throw new FileNotFoundException("Unknown synthetic document");
        }
        addToyDocumentRow(documents, toy);
        return documents;
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        SafToyCatalog.ToyContent toy = documentId != null ? SafToyCatalog.catalog().get(documentId) : null;
        if (toy == null) {
            throw new FileNotFoundException("Unknown synthetic document");
        }
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("Unsupported open mode; read-only required");
        }
        if (signal != null && signal.isCanceled()) {
            throw new OperationCanceledException();
        }
        return SafToyCatalog.openToyPipe(toy, mode, signal, pipeWriterExecutor);
    }

    @Override
    public Bundle getDocumentMetadata(String documentId) throws FileNotFoundException {
        if (documentId == null) {
            throw new FileNotFoundException("Missing synthetic document ID");
        }
        if (ROOT_DOCUMENT_ID.equals(documentId)) {
            return null;
        }
        SafToyCatalog.ToyContent toy = SafToyCatalog.catalog().get(documentId);
        if (toy == null) {
            throw new FileNotFoundException("Unknown synthetic document");
        }
        Bundle metadata = new Bundle();
        metadata.putString("display_name", toy.displayName);
        metadata.putString("mime_type", DOCUMENTS_MIME_TYPE);
        // Size is intentionally absent: callers must handle unknown-size pipe streams.
        return metadata;
    }

    private static void addToyDocumentRow(MatrixCursor cursor, SafToyCatalog.ToyContent toy) {
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(DocumentsContract.Document.COLUMN_DOCUMENT_ID, toy.documentId);
        row.add(DocumentsContract.Document.COLUMN_DISPLAY_NAME, toy.displayName);
        row.add(DocumentsContract.Document.COLUMN_MIME_TYPE, DOCUMENTS_MIME_TYPE);
        row.add(DocumentsContract.Document.COLUMN_SIZE, null);
        row.add(DocumentsContract.Document.COLUMN_LAST_MODIFIED, null);
        row.add(DocumentsContract.Document.COLUMN_FLAGS, 0);
    }
}
