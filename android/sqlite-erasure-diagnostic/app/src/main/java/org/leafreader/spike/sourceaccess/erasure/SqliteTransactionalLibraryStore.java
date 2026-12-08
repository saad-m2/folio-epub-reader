package org.leafreader.spike.sourceaccess.erasure;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Real SQLite-backed {@link TransactionalStoreBackend} for the A02 lifecycle/erasure diagnostic.
 *
 * <p>Persisted records live in a private SQLite database using DELETE journal mode (no -wal/-shm
 * orphan files). Active session handles are kept strictly in-memory and are never written to SQLite.
 * Record mutations execute inside an open SQLite transaction; session mutations are staged in memory
 * and swapped only after a successful commit.
 */
public final class SqliteTransactionalLibraryStore implements TransactionalStoreBackend {

    public static final String DATABASE_NAME = "leaf_erasure_diagnostic.db";
    private static final String TABLE_RECORDS = "erasure_records";

    private final Context context;
    private final String dbName;
    private final LinkedHashMap<String, ActiveSessionHandle> sessions = new LinkedHashMap<>();
    private Helper helper;
    private SQLiteDatabase db;
    private boolean transactionActive;

    public SqliteTransactionalLibraryStore(Context context) {
        this(context, DATABASE_NAME);
    }

    public SqliteTransactionalLibraryStore(Context context, String dbName) {
        this.context = Objects.requireNonNull(context, "context").getApplicationContext();
        this.dbName = requireNonBlank(dbName, "dbName");
        openInternal();
    }

    private synchronized void openInternal() {
        if (db != null && db.isOpen()) {
            return;
        }
        helper = new Helper(context, dbName);
        helper.setWriteAheadLoggingEnabled(false);
        db = helper.getWritableDatabase();
        // Defensive: ensure DELETE journal mode so close/delete leaves no WAL/SHM residue.
        enforceDeleteJournalMode(db);
    }

    private static void enforceDeleteJournalMode(SQLiteDatabase database) {
        Cursor cursor = null;
        try {
            cursor = database.rawQuery("PRAGMA journal_mode=DELETE", null);
            if (cursor != null) {
                cursor.moveToFirst();
            }
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    /**
     * Simulates process restart: closes the SQLite helper, drops all in-memory active sessions, and
     * reopens the database from private disk.
     */
    public synchronized void closeAndReopen() {
        if (transactionActive) {
            throw new IllegalStateException("cannot closeAndReopen during active transaction");
        }
        closeInternal();
        sessions.clear();
        openInternal();
    }

    /**
     * Closes the database and deletes it completely from private app storage, including any residual
     * SQLite sidecar files.
     */
    public synchronized void deleteDatabaseCompletely() {
        if (transactionActive) {
            throw new IllegalStateException("cannot deleteDatabaseCompletely during active transaction");
        }
        closeInternal();
        sessions.clear();
        context.deleteDatabase(dbName);
        deleteResidualDatabaseFiles();
    }

    private void closeInternal() {
        if (db != null) {
            try {
                if (db.isOpen()) {
                    db.close();
                }
            } finally {
                db = null;
            }
        }
        if (helper != null) {
            try {
                helper.close();
            } finally {
                helper = null;
            }
        }
    }

    private void deleteResidualDatabaseFiles() {
        File databasesDir = new File(context.getApplicationInfo().dataDir, "databases");
        deleteIfExists(new File(databasesDir, dbName));
        deleteIfExists(new File(databasesDir, dbName + "-journal"));
        deleteIfExists(new File(databasesDir, dbName + "-wal"));
        deleteIfExists(new File(databasesDir, dbName + "-shm"));
    }

    private static void deleteIfExists(File file) {
        if (file.exists() && !file.delete() && file.exists()) {
            throw new IllegalStateException("Unable to delete residual file: " + file.getName());
        }
    }

    @Override
    public synchronized ErasureRecord getRecord(String bookId) {
        requireNonBlank(bookId, "bookId");
        ensureOpen();
        Cursor cursor = db.query(TABLE_RECORDS, null, "book_id = ?", new String[] { bookId },
                null, null, null, "1");
        try {
            if (!cursor.moveToFirst()) {
                return null;
            }
            return readRecord(cursor);
        } finally {
            cursor.close();
        }
    }

    @Override
    public synchronized ErasureRecord getRecordByDocumentUri(String documentUri) {
        requireNonBlank(documentUri, "documentUri");
        ensureOpen();
        Cursor cursor = db.query(TABLE_RECORDS, null, "document_uri = ?", new String[] { documentUri },
                null, null, null, "1");
        try {
            if (!cursor.moveToFirst()) {
                return null;
            }
            return readRecord(cursor);
        } finally {
            cursor.close();
        }
    }

    @Override
    public synchronized ErasureRecord getRecordByPackageIdHint(String packageIdHint) {
        requireNonBlank(packageIdHint, "packageIdHint");
        ensureOpen();
        Cursor cursor = db.query(TABLE_RECORDS, null, "package_id_hint = ?",
                new String[] { packageIdHint }, null, null, null, "1");
        try {
            if (!cursor.moveToFirst()) {
                return null;
            }
            return readRecord(cursor);
        } finally {
            cursor.close();
        }
    }

    @Override
    public synchronized List<ErasureRecord> records() {
        ensureOpen();
        List<ErasureRecord> out = new ArrayList<ErasureRecord>();
        Cursor cursor = db.query(TABLE_RECORDS, null, null, null, null, null, "book_id ASC");
        try {
            while (cursor.moveToNext()) {
                out.add(readRecord(cursor));
            }
        } finally {
            cursor.close();
        }
        return List.copyOf(out);
    }

    @Override
    public synchronized ActiveSessionHandle getSession(String sessionId) {
        requireNonBlank(sessionId, "sessionId");
        return sessions.get(sessionId);
    }

    @Override
    public synchronized List<ActiveSessionHandle> sessionsForBook(String bookId) {
        requireNonBlank(bookId, "bookId");
        List<ActiveSessionHandle> matches = new ArrayList<ActiveSessionHandle>();
        for (ActiveSessionHandle session : sessions.values()) {
            if (bookId.equals(session.bookId())) {
                matches.add(session);
            }
        }
        return List.copyOf(matches);
    }

    @Override
    public synchronized Transaction beginTransaction() {
        ensureOpen();
        if (transactionActive) {
            throw new IllegalStateException("transaction already active");
        }
        db.beginTransaction();
        transactionActive = true;
        return new Tx(new LinkedHashMap<String, ActiveSessionHandle>(sessions));
    }

    @Override
    public synchronized StoreSnapshot snapshot() {
        ensureOpen();
        if (transactionActive) {
            throw new IllegalStateException("cannot snapshot during active transaction");
        }
        LinkedHashMap<String, ErasureRecord> copy = new LinkedHashMap<String, ErasureRecord>();
        for (ErasureRecord record : records()) {
            copy.put(record.bookId(), record);
        }
        return new StoreSnapshot(copy);
    }

    @Override
    public synchronized void restore(StoreSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        ensureOpen();
        if (transactionActive) {
            throw new IllegalStateException("cannot restore during active transaction");
        }
        db.beginTransaction();
        try {
            db.delete(TABLE_RECORDS, null, null);
            LinkedHashMap<String, ErasureRecord> restored = snapshot.copyRecords();
            for (Map.Entry<String, ErasureRecord> entry : restored.entrySet()) {
                insertOrReplaceRecord(entry.getValue());
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        sessions.clear(); // restart drops all in-memory active sessions
    }

    synchronized void commit(Tx tx) {
        ensureOpen();
        if (!transactionActive || tx.closed) {
            throw new IllegalStateException("transaction is not active");
        }
        try {
            db.setTransactionSuccessful();
            db.endTransaction();
        } catch (RuntimeException e) {
            // If ending the transaction fails after success was marked, do not swap session state.
            tx.closed = true;
            transactionActive = false;
            throw e;
        }
        sessions.clear();
        sessions.putAll(tx.stagedSessions);
        tx.closed = true;
        transactionActive = false;
    }

    synchronized void rollback(Tx tx) {
        if (!transactionActive || tx.closed) {
            throw new IllegalStateException("transaction is not active");
        }
        try {
            if (db != null && db.isOpen()) {
                db.endTransaction();
            }
        } finally {
            // Discard staged session mutations regardless.
            tx.closed = true;
            transactionActive = false;
        }
    }

    private void ensureOpen() {
        if (db == null || !db.isOpen()) {
            throw new IllegalStateException("store is not open");
        }
    }

    private void insertOrReplaceRecord(ErasureRecord record) {
        ContentValues values = new ContentValues();
        values.put("book_id", record.bookId());
        values.put("document_uri", record.documentUri());
        values.put("provider_authority", record.providerAuthority());
        values.put("content_sha256", record.contentSha256());
        if (record.packageIdHint() == null) {
            values.putNull("package_id_hint");
        } else {
            values.put("package_id_hint", record.packageIdHint());
        }
        values.put("has_cached_cover", record.hasCachedCover() ? 1 : 0);
        if (record.savedLocator() == null) {
            values.putNull("saved_locator");
        } else {
            values.put("saved_locator", record.savedLocator());
        }
        values.put("progress_percent", record.progressPercent());
        values.put("access_generation", record.accessGeneration());
        db.insertOrThrow(TABLE_RECORDS, null, values);
    }

    private void deleteRecord(String bookId) {
        db.delete(TABLE_RECORDS, "book_id = ?", new String[] { bookId });
    }

    private static ErasureRecord readRecord(Cursor cursor) {
        String bookId = cursor.getString(cursor.getColumnIndexOrThrow("book_id"));
        String documentUri = cursor.getString(cursor.getColumnIndexOrThrow("document_uri"));
        String providerAuthority = cursor.getString(cursor.getColumnIndexOrThrow("provider_authority"));
        String contentSha256 = cursor.getString(cursor.getColumnIndexOrThrow("content_sha256"));
        String packageIdHint = cursor.isNull(cursor.getColumnIndexOrThrow("package_id_hint"))
                ? null
                : cursor.getString(cursor.getColumnIndexOrThrow("package_id_hint"));
        boolean hasCachedCover = cursor.getInt(cursor.getColumnIndexOrThrow("has_cached_cover")) != 0;
        String savedLocator = cursor.isNull(cursor.getColumnIndexOrThrow("saved_locator"))
                ? null
                : cursor.getString(cursor.getColumnIndexOrThrow("saved_locator"));
        int progressPercent = cursor.getInt(cursor.getColumnIndexOrThrow("progress_percent"));
        long accessGeneration = cursor.getLong(cursor.getColumnIndexOrThrow("access_generation"));
        return new ErasureRecord(
                bookId,
                documentUri,
                providerAuthority,
                contentSha256,
                packageIdHint,
                hasCachedCover,
                savedLocator,
                progressPercent,
                accessGeneration);
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static final class Helper extends SQLiteOpenHelper {
        private static final int SCHEMA_VERSION = 1;

        private Helper(Context context, String dbName) {
            super(context, dbName, null, SCHEMA_VERSION);
        }

        @Override
        public void onConfigure(SQLiteDatabase db) {
            super.onConfigure(db);
            db.disableWriteAheadLogging();
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE_RECORDS + " ("
                    + "book_id TEXT NOT NULL PRIMARY KEY,"
                    + "document_uri TEXT NOT NULL UNIQUE,"
                    + "provider_authority TEXT NOT NULL,"
                    + "content_sha256 TEXT NOT NULL,"
                    + "package_id_hint TEXT UNIQUE,"
                    + "has_cached_cover INTEGER NOT NULL,"
                    + "saved_locator TEXT,"
                    + "progress_percent INTEGER NOT NULL,"
                    + "access_generation INTEGER NOT NULL"
                    + ")");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            throw new IllegalStateException("No schema upgrades defined");
        }

        @Override
        public void onOpen(SQLiteDatabase db) {
            super.onOpen(db);
            // Enforce DELETE journal mode so deleting the DB leaves zero orphaned WAL/SHM files.
            Cursor cursor = null;
            try {
                cursor = db.rawQuery("PRAGMA journal_mode=DELETE", null);
                if (cursor != null) {
                    cursor.moveToFirst();
                }
            } finally {
                if (cursor != null) {
                    cursor.close();
                }
            }
        }
    }

    private final class Tx implements Transaction {
        private final LinkedHashMap<String, ActiveSessionHandle> stagedSessions;
        private boolean closed;

        private Tx(LinkedHashMap<String, ActiveSessionHandle> stagedSessions) {
            this.stagedSessions = stagedSessions;
        }

        @Override
        public void putRecord(ErasureRecord record) {
            ensureOpen();
            Objects.requireNonNull(record, "record");
            // Execute inside the open SQLite transaction; unique-constraint failures roll back.
            deleteRecord(record.bookId());
            insertOrReplaceRecord(record);
        }

        @Override
        public void removeRecord(String bookId) {
            ensureOpen();
            requireNonBlank(bookId, "bookId");
            deleteRecord(bookId);
        }

        @Override
        public void putSession(ActiveSessionHandle session) {
            ensureOpen();
            Objects.requireNonNull(session, "session");
            stagedSessions.put(session.sessionId(), session);
        }

        @Override
        public void removeSession(String sessionId) {
            ensureOpen();
            requireNonBlank(sessionId, "sessionId");
            stagedSessions.remove(sessionId);
        }

        @Override
        public void removeSessionsForBook(String bookId) {
            ensureOpen();
            requireNonBlank(bookId, "bookId");
            stagedSessions.entrySet().removeIf(entry -> bookId.equals(entry.getValue().bookId()));
        }

        @Override
        public void commit() {
            SqliteTransactionalLibraryStore.this.commit(this);
        }

        @Override
        public void rollback() {
            SqliteTransactionalLibraryStore.this.rollback(this);
        }

        private void ensureOpen() {
            if (closed) {
                throw new IllegalStateException("transaction is closed");
            }
        }
    }
}