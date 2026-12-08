package org.leafreader.spike.saf;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import org.leafreader.spike.saf.core.SafFixtureIdentity;

import java.io.FileNotFoundException;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Read-only synthetic temporary-share {@link ContentProvider} for the A02 SAF feasibility
 * probe.
 *
 * <p>Serves ONLY exact canonical temporary grant URIs under the
 * {@code org.leafreader.spike.saf.temp} authority, validated through
 * {@link SafFixtureIdentity#extractKnownTempDocumentId(Uri)}. It is intentionally not a
 * {@link android.provider.DocumentsProvider} and accepts read-only access only; no writes,
 * no persistable grants, no arbitrary paths and no real book content are served.
 */
public final class SafTempShareProvider extends ContentProvider {

    private final ThreadPoolExecutor pipeWriterExecutor = SafToyCatalog.createPipeWriterExecutor("saf-probe-temp");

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
    public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (!SafFixtureIdentity.isValidSyntheticTempUri(uri)) {
            throw new FileNotFoundException("Unknown synthetic temp document");
        }
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("Unsupported open mode; read-only required");
        }
        if (signal != null && signal.isCanceled()) {
            throw new OperationCanceledException();
        }
        String documentId = SafFixtureIdentity.extractKnownTempDocumentId(uri);
        SafToyCatalog.ToyContent toy = SafToyCatalog.catalog().get(documentId);
        if (toy == null) {
            throw new FileNotFoundException("Unknown synthetic temp document");
        }
        return SafToyCatalog.openToyPipe(toy, mode, signal, pipeWriterExecutor);
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return openFile(uri, mode, null);
    }

    @Override
    public String getType(Uri uri) {
        if (SafFixtureIdentity.isValidSyntheticTempUri(uri)) {
            return SafFixtureIdentity.DOCUMENTS_MIME_TYPE;
        }
        return null;
    }

    @Override
    public Cursor query(
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs,
            String sortOrder) {
        if (!SafFixtureIdentity.isValidSyntheticTempUri(uri)) {
            return null;
        }
        String[] columns = resolveTempProjection(projection);
        MatrixCursor cursor = new MatrixCursor(columns);
        String documentId = SafFixtureIdentity.extractKnownTempDocumentId(uri);
        SafToyCatalog.ToyContent toy = SafToyCatalog.catalog().get(documentId);
        if (toy == null) {
            return null;
        }
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(OpenableColumns.DISPLAY_NAME, toy.displayName);
        row.add(OpenableColumns.SIZE, null);
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only synthetic temp share provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String whereClause, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only synthetic temp share provider");
    }

    @Override
    public int delete(Uri uri, String whereClause, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only synthetic temp share provider");
    }

    private static String[] resolveTempProjection(String[] projection) {
        if (projection == null || projection.length == 0) {
            return new String[] { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
        }
        return projection;
    }
}
