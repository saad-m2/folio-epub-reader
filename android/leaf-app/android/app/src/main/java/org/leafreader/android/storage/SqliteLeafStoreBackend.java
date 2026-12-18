package org.leafreader.android.storage;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.leafreader.android.core.model.AppSettingsRecord;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.UriBindingRecord;
import org.leafreader.android.core.store.LeafStoreBackend;

/**
 * Dual-DB SQLite backend for the Leaf Android local foundation.
 *
 * <p>Main DB: app-private databases/leaf_library.db (books, settings, fonts, migrations).
 * Bindings DB: no-backup files dir/leaf_device_bindings.db (device-bound URI bindings, migrations).
 */
public final class SqliteLeafStoreBackend implements LeafStoreBackend {

    private static final String MAIN_DB_NAME = "leaf_library.db";
    private static final String BINDINGS_DB_NAME = "leaf_device_bindings.db";

    private static final String T_BOOKS = "library_books";
    private static final String T_SETTINGS = "app_settings";
    private static final String T_FONTS = "font_records";
    private static final String T_BINDINGS_ATTACHED = "bindings.device_uri_bindings";

    private final MainDbHelper mainHelper;
    private final SQLiteDatabase libraryDb;
    private final Object lock = new Object();

    public SqliteLeafStoreBackend(Context context) {
        Objects.requireNonNull(context, "context");
        Context appContext = context.getApplicationContext();
        File bindingsFile = new File(appContext.getNoBackupFilesDir(), BINDINGS_DB_NAME);
        BindingsDbHelper initBindingsHelper = new BindingsDbHelper(appContext, bindingsFile.getAbsolutePath());
        try {
            initBindingsHelper.setWriteAheadLoggingEnabled(false);
            SQLiteDatabase initBindingsDb = initBindingsHelper.getWritableDatabase();
            configureDatabase(initBindingsDb);
            verifySchemaVersion(initBindingsDb, LeafDatabaseMigrations.BINDINGS_SCHEMA_VERSION);
            initBindingsDb.close();
        } finally {
            initBindingsHelper.close();
        }
        this.mainHelper = new MainDbHelper(appContext);
        this.mainHelper.setWriteAheadLoggingEnabled(false);
        this.libraryDb = mainHelper.getWritableDatabase();
        configureDatabase(this.libraryDb);
        verifySchemaVersion(this.libraryDb, LeafDatabaseMigrations.MAIN_SCHEMA_VERSION);
        // Attach the backup-excluded bindings DB onto the main SQLite connection so a single
        // SQLite transaction atomically commits or rolls back both files via master journal.
        String escapedPath = bindingsFile.getAbsolutePath().replace("'", "''");
        this.libraryDb.execSQL("ATTACH DATABASE '" + escapedPath + "' AS bindings");
    }

    private static void configureDatabase(SQLiteDatabase db) {
        db.disableWriteAheadLogging();
        db.setForeignKeyConstraintsEnabled(true);
        Cursor cursor = db.rawQuery("PRAGMA journal_mode=DELETE", null);
        try {
            // Consume the row so the pragma is applied.
            if (cursor.moveToFirst()) {
                // expected: "delete"
            }
        } finally {
            cursor.close();
        }
    }

    private static void verifySchemaVersion(SQLiteDatabase db, int expectedVersion) {
        int version = LeafDatabaseMigrations.currentVersion(db);
        if (version != expectedVersion) {
            throw new IllegalStateException("Unexpected schema version: " + version + " (expected " + expectedVersion + ")");
        }
    }

    @Override
    public Transaction beginTransaction() {
        synchronized (lock) {
            libraryDb.beginTransaction();
            return new DualTransaction(libraryDb, lock);
        }
    }

    @Override
    public LibraryBookRecord getBook(String bookId) {
        synchronized (lock) {
            requireNonBlank(bookId, "bookId");
            Cursor c = libraryDb.query(T_BOOKS, null, "book_id = ?", new String[] { bookId }, null, null, null);
            try {
                if (!c.moveToFirst()) {
                    return null;
                }
                return readBook(c);
            } finally {
                c.close();
            }
        }
    }

    @Override
    public LibraryBookRecord getBookBySha256(String sha256) {
        synchronized (lock) {
            requireNonBlank(sha256, "sha256");
            Cursor c = libraryDb.query(T_BOOKS, null, "content_sha256 = ?", new String[] { sha256 }, null, null, null, "1");
            try {
                if (!c.moveToFirst()) {
                    return null;
                }
                return readBook(c);
            } finally {
                c.close();
            }
        }
    }

    @Override
    public LibraryBookRecord getBookByPackageIdHint(String hint) {
        synchronized (lock) {
            requireNonBlank(hint, "hint");
            Cursor c = libraryDb.query(T_BOOKS, null, "package_id_hint = ?", new String[] { hint }, null, null, null, "1");
            try {
                if (!c.moveToFirst()) {
                    return null;
                }
                return readBook(c);
            } finally {
                c.close();
            }
        }
    }

    @Override
    public List<LibraryBookRecord> listBooksOrderedByLastOpened() {
        synchronized (lock) {
            Cursor c = libraryDb.query(T_BOOKS, null, null, null, null, null,
                    "last_opened_at_epoch_ms DESC, updated_at_epoch_ms DESC, book_id ASC");
            try {
                List<LibraryBookRecord> out = new ArrayList<LibraryBookRecord>();
                while (c.moveToNext()) {
                    out.add(readBook(c));
                }
                return out;
            } finally {
                c.close();
            }
        }
    }

    @Override
    public UriBindingRecord getUriBinding(String bookId) {
        synchronized (lock) {
            requireNonBlank(bookId, "bookId");
            Cursor c = libraryDb.query(T_BINDINGS_ATTACHED, null, "book_id = ?", new String[] { bookId }, null, null, null);
            try {
                if (!c.moveToFirst()) {
                    return null;
                }
                return readBinding(c);
            } finally {
                c.close();
            }
        }
    }

    @Override
    public UriBindingRecord getUriBindingByUri(String documentUri) {
        synchronized (lock) {
            requireNonBlank(documentUri, "documentUri");
            Cursor c = libraryDb.query(T_BINDINGS_ATTACHED, null, "document_uri = ?", new String[] { documentUri }, null, null, null, "1");
            try {
                if (!c.moveToFirst()) {
                    return null;
                }
                return readBinding(c);
            } finally {
                c.close();
            }
        }
    }

    @Override
    public AppSettingsRecord getSettings() {
        synchronized (lock) {
            Cursor c = libraryDb.query(T_SETTINGS, null, "settings_id = 1", null, null, null, null);
            try {
                if (!c.moveToFirst()) {
                    return AppSettingsRecord.defaults(0L);
                }
                String mode = c.getString(c.getColumnIndexOrThrow("mode"));
                String pageLayout = c.getString(c.getColumnIndexOrThrow("page_layout"));
                String appearanceJson = getNullableString(c, "appearance_json");
                long updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at_epoch_ms"));
                String updatedBy = getNullableString(c, "updated_by");
                String preferredFontFamily = getNullableString(c, "preferred_font_family");
                return new AppSettingsRecord(mode, pageLayout, appearanceJson, updatedAt, updatedBy, preferredFontFamily);
            } finally {
                c.close();
            }
        }
    }

    @Override
    public List<FontRecord> listFonts() {
        synchronized (lock) {
            Cursor c = libraryDb.query(T_FONTS, null, null, null, null, null, "installed_at_epoch_ms ASC, font_id ASC");
            try {
                List<FontRecord> out = new ArrayList<FontRecord>();
                while (c.moveToNext()) {
                    out.add(readFont(c));
                }
                return out;
            } finally {
                c.close();
            }
        }
    }

    @Override
    public FontRecord getFont(String fontId) {
        synchronized (lock) {
            requireNonBlank(fontId, "fontId");
            Cursor c = libraryDb.query(T_FONTS, null, "font_id = ?", new String[] { fontId }, null, null, null);
            try {
                if (!c.moveToFirst()) {
                    return null;
                }
                return readFont(c);
            } finally {
                c.close();
            }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            RuntimeException first = null;
            try {
                if (libraryDb.isOpen()) {
                    libraryDb.execSQL("DETACH DATABASE bindings");
                }
            } catch (RuntimeException e) {
                first = e;
            }
            try {
                libraryDb.close();
            } catch (RuntimeException e) {
                if (first == null) {
                    first = e;
                }
            }
            try {
                mainHelper.close();
            } catch (RuntimeException e) {
                if (first == null) {
                    first = e;
                }
            }
            if (first != null) {
                throw first;
            }
        }
    }

    private static LibraryBookRecord readBook(Cursor c) {
        String bookId = c.getString(c.getColumnIndexOrThrow("book_id"));
        String title = c.getString(c.getColumnIndexOrThrow("title"));
        String author = c.getString(c.getColumnIndexOrThrow("author"));
        String packageIdHint = getNullableString(c, "package_id_hint");
        String contentSha256 = c.getString(c.getColumnIndexOrThrow("content_sha256"));
        long byteLength = c.getLong(c.getColumnIndexOrThrow("byte_length"));
        double progress = c.getDouble(c.getColumnIndexOrThrow("progress"));
        String availabilityRaw = c.getString(c.getColumnIndexOrThrow("availability"));
        int accessGeneration = c.getInt(c.getColumnIndexOrThrow("access_generation"));
        String locatorJson = getNullableString(c, "locator_json");
        String coverMime = getNullableString(c, "cover_mime");
        String coverKey = getNullableString(c, "cover_key");
        long addedAt = c.getLong(c.getColumnIndexOrThrow("added_at_epoch_ms"));
        long lastOpenedAt = c.getLong(c.getColumnIndexOrThrow("last_opened_at_epoch_ms"));
        long updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at_epoch_ms"));
        long posUpdatedAt = c.getLong(c.getColumnIndexOrThrow("position_updated_at_epoch_ms"));
        String posUpdatedBy = getNullableString(c, "position_updated_by");
        boolean posSyncInit = c.getInt(c.getColumnIndexOrThrow("position_sync_initialized")) != 0;
        BookAvailability availability = BookAvailability.valueOf(availabilityRaw);
        return new LibraryBookRecord(
                bookId,
                title,
                author,
                packageIdHint,
                contentSha256,
                byteLength,
                progress,
                availability,
                accessGeneration,
                locatorJson,
                coverMime,
                coverKey,
                addedAt,
                lastOpenedAt,
                updatedAt,
                posUpdatedAt,
                posUpdatedBy,
                posSyncInit);
    }

    private static UriBindingRecord readBinding(Cursor c) {
        String bookId = c.getString(c.getColumnIndexOrThrow("book_id"));
        String documentUri = c.getString(c.getColumnIndexOrThrow("document_uri"));
        String providerAuthority = c.getString(c.getColumnIndexOrThrow("provider_authority"));
        boolean grantPersisted = c.getInt(c.getColumnIndexOrThrow("grant_persisted")) != 0;
        long boundAt = c.getLong(c.getColumnIndexOrThrow("bound_at_epoch_ms"));
        return new UriBindingRecord(bookId, documentUri, providerAuthority, grantPersisted, boundAt);
    }

    private static FontRecord readFont(Cursor c) {
        String fontId = c.getString(c.getColumnIndexOrThrow("font_id"));
        String familyName = c.getString(c.getColumnIndexOrThrow("family_name"));
        String sourceKind = c.getString(c.getColumnIndexOrThrow("source_kind"));
        String fileKey = c.getString(c.getColumnIndexOrThrow("file_key"));
        long installedAt = c.getLong(c.getColumnIndexOrThrow("installed_at_epoch_ms"));
        return new FontRecord(fontId, familyName, sourceKind, fileKey, installedAt);
    }

    private static String getNullableString(Cursor c, String column) {
        int idx = c.getColumnIndexOrThrow(column);
        if (c.isNull(idx)) {
            return null;
        }
        return c.getString(idx);
    }

    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private static final class DualTransaction implements Transaction {
        private final SQLiteDatabase libraryDb;
        private final Object lock;
        private boolean finished;

        DualTransaction(SQLiteDatabase libraryDb, Object lock) {
            this.libraryDb = libraryDb;
            this.lock = lock;
        }

        @Override
        public void putBook(LibraryBookRecord record) {
            synchronized (lock) {
                ensureActive();
                Objects.requireNonNull(record, "record");
                // Safe write: delete by PK then insert (never CONFLICT_REPLACE).
                libraryDb.delete(T_BOOKS, "book_id = ?", new String[] { record.bookId() });
                ContentValues v = new ContentValues();
                v.put("book_id", record.bookId());
                v.put("title", record.title());
                v.put("author", record.author());
                if (record.packageIdHint() == null) {
                    v.putNull("package_id_hint");
                } else {
                    v.put("package_id_hint", record.packageIdHint());
                }
                v.put("content_sha256", record.contentSha256());
                v.put("byte_length", Long.valueOf(record.byteLength()));
                v.put("progress", Double.valueOf(record.progress()));
                v.put("availability", record.availability().name());
                v.put("access_generation", Integer.valueOf(record.accessGeneration()));
                if (record.locatorJson() == null) {
                    v.putNull("locator_json");
                } else {
                    v.put("locator_json", record.locatorJson());
                }
                if (record.coverMime() == null) {
                    v.putNull("cover_mime");
                } else {
                    v.put("cover_mime", record.coverMime());
                }
                if (record.coverKey() == null) {
                    v.putNull("cover_key");
                } else {
                    v.put("cover_key", record.coverKey());
                }
                v.put("added_at_epoch_ms", Long.valueOf(record.addedAtEpochMs()));
                v.put("last_opened_at_epoch_ms", Long.valueOf(record.lastOpenedAtEpochMs()));
                v.put("updated_at_epoch_ms", Long.valueOf(record.updatedAtEpochMs()));
                v.put("position_updated_at_epoch_ms", Long.valueOf(record.positionUpdatedAtEpochMs()));
                if (record.positionUpdatedBy() == null) {
                    v.putNull("position_updated_by");
                } else {
                    v.put("position_updated_by", record.positionUpdatedBy());
                }
                v.put("position_sync_initialized", record.positionSyncInitialized() ? Integer.valueOf(1) : Integer.valueOf(0));
                libraryDb.insertOrThrow(T_BOOKS, null, v);
            }
        }

        @Override
        public void removeBook(String bookId) {
            synchronized (lock) {
                ensureActive();
                requireNonBlank(bookId, "bookId");
                libraryDb.delete(T_BOOKS, "book_id = ?", new String[] { bookId });
            }
        }

        @Override
        public void putUriBinding(UriBindingRecord record) {
            synchronized (lock) {
                ensureActive();
                Objects.requireNonNull(record, "record");
                // Safe write: delete by PK then insert (never CONFLICT_REPLACE).
                libraryDb.delete(T_BINDINGS_ATTACHED, "book_id = ?", new String[] { record.bookId() });
                ContentValues v = new ContentValues();
                v.put("book_id", record.bookId());
                v.put("document_uri", record.documentUri());
                v.put("provider_authority", record.providerAuthority());
                v.put("grant_persisted", record.grantPersisted() ? Integer.valueOf(1) : Integer.valueOf(0));
                v.put("bound_at_epoch_ms", Long.valueOf(record.boundAtEpochMs()));
                libraryDb.insertOrThrow(T_BINDINGS_ATTACHED, null, v);
            }
        }

        @Override
        public void removeUriBinding(String bookId) {
            synchronized (lock) {
                ensureActive();
                requireNonBlank(bookId, "bookId");
                libraryDb.delete(T_BINDINGS_ATTACHED, "book_id = ?", new String[] { bookId });
            }
        }

        @Override
        public void putSettings(AppSettingsRecord record) {
            synchronized (lock) {
                ensureActive();
                Objects.requireNonNull(record, "record");
                libraryDb.delete(T_SETTINGS, "settings_id = 1", null);
                ContentValues v = new ContentValues();
                v.put("settings_id", Integer.valueOf(1));
                v.put("mode", record.mode());
                v.put("page_layout", record.pageLayout());
                if (record.appearanceJson() == null) {
                    v.putNull("appearance_json");
                } else {
                    v.put("appearance_json", record.appearanceJson());
                }
                v.put("updated_at_epoch_ms", Long.valueOf(record.updatedAtEpochMs()));
                if (record.updatedBy() == null) {
                    v.putNull("updated_by");
                } else {
                    v.put("updated_by", record.updatedBy());
                }
                if (record.preferredFontFamily() == null) {
                    v.putNull("preferred_font_family");
                } else {
                    v.put("preferred_font_family", record.preferredFontFamily());
                }
                libraryDb.insertOrThrow(T_SETTINGS, null, v);
            }
        }

        @Override
        public void putFont(FontRecord record) {
            synchronized (lock) {
                ensureActive();
                Objects.requireNonNull(record, "record");
                libraryDb.delete(T_FONTS, "font_id = ?", new String[] { record.fontId() });
                ContentValues v = new ContentValues();
                v.put("font_id", record.fontId());
                v.put("family_name", record.familyName());
                v.put("source_kind", record.sourceKind());
                v.put("file_key", record.fileKey());
                v.put("installed_at_epoch_ms", Long.valueOf(record.installedAtEpochMs()));
                libraryDb.insertOrThrow(T_FONTS, null, v);
            }
        }

        @Override
        public void removeFont(String fontId) {
            synchronized (lock) {
                ensureActive();
                requireNonBlank(fontId, "fontId");
                libraryDb.delete(T_FONTS, "font_id = ?", new String[] { fontId });
            }
        }

        @Override
        public void commit() {
            synchronized (lock) {
                ensureActive();
                libraryDb.setTransactionSuccessful();
                libraryDb.endTransaction();
                finished = true;
            }
        }

        @Override
        public void rollback() {
            synchronized (lock) {
                if (finished) {
                    return;
                }
                try {
                    if (libraryDb.inTransaction()) {
                        libraryDb.endTransaction();
                    }
                } finally {
                    finished = true;
                }
            }
        }

        private void ensureActive() {
            if (finished) {
                throw new IllegalStateException("Transaction already finished");
            }
            if (!libraryDb.inTransaction()) {
                throw new IllegalStateException("Transaction is not active");
            }
        }
    }

    private static final class MainDbHelper extends SQLiteOpenHelper {
        MainDbHelper(Context context) {
            super(context, MAIN_DB_NAME, null, LeafDatabaseMigrations.MAIN_SCHEMA_VERSION);
        }

        @Override
        public void onConfigure(SQLiteDatabase db) {
            super.onConfigure(db);
            db.setForeignKeyConstraintsEnabled(true);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            applyAllMigrations(db);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            applyAllMigrations(db);
        }

        @Override
        public void onOpen(SQLiteDatabase db) {
            super.onOpen(db);
            db.setForeignKeyConstraintsEnabled(true);
        }

        private void applyAllMigrations(SQLiteDatabase db) {
            long nowMs = System.currentTimeMillis();
            LeafDatabaseMigrations.applyMigrations(db, new LeafDatabaseMigrations.Migration[] {
                    new LeafDatabaseMigrations.Migration() {
                        @Override
                        public int version() {
                            return 1;
                        }

                        @Override
                        public void apply(SQLiteDatabase database) {
                            database.execSQL(
                                    "CREATE TABLE IF NOT EXISTS library_books ("
                                            + "book_id TEXT PRIMARY KEY, "
                                            + "title TEXT NOT NULL, "
                                            + "author TEXT NOT NULL, "
                                            + "package_id_hint TEXT NULL, "
                                            + "content_sha256 TEXT NOT NULL, "
                                            + "byte_length INTEGER NOT NULL, "
                                            + "progress REAL NOT NULL, "
                                            + "availability TEXT NOT NULL, "
                                            + "access_generation INTEGER NOT NULL, "
                                            + "locator_json TEXT NULL, "
                                            + "cover_mime TEXT NULL, "
                                            + "cover_key TEXT NULL, "
                                            + "added_at_epoch_ms INTEGER NOT NULL, "
                                            + "last_opened_at_epoch_ms INTEGER NOT NULL, "
                                            + "updated_at_epoch_ms INTEGER NOT NULL"
                                            + ")");
                            database.execSQL(
                                    "CREATE INDEX IF NOT EXISTS idx_library_books_last_opened "
                                            + "ON library_books(last_opened_at_epoch_ms DESC)");
                            database.execSQL(
                                    "CREATE INDEX IF NOT EXISTS idx_library_books_sha256 "
                                            + "ON library_books(content_sha256)");
                            database.execSQL(
                                    "CREATE TABLE IF NOT EXISTS app_settings ("
                                            + "settings_id INTEGER PRIMARY KEY CHECK (settings_id = 1), "
                                            + "mode TEXT NOT NULL, "
                                            + "page_layout TEXT NOT NULL, "
                                            + "appearance_json TEXT NULL, "
                                            + "updated_at_epoch_ms INTEGER NOT NULL"
                                            + ")");
                            database.execSQL(
                                    "CREATE TABLE IF NOT EXISTS font_records ("
                                            + "font_id TEXT PRIMARY KEY, "
                                            + "family_name TEXT NOT NULL, "
                                            + "source_kind TEXT NOT NULL, "
                                            + "file_key TEXT NOT NULL, "
                                            + "installed_at_epoch_ms INTEGER NOT NULL"
                                            + ")");
                        }
                    },
                    new LeafDatabaseMigrations.Migration() {
                        @Override
                        public int version() {
                            return 2;
                        }

                        @Override
                        public void apply(SQLiteDatabase database) {
                            database.execSQL("ALTER TABLE library_books ADD COLUMN position_updated_at_epoch_ms INTEGER NOT NULL DEFAULT 0");
                            database.execSQL("ALTER TABLE library_books ADD COLUMN position_updated_by TEXT NULL");
                            database.execSQL("ALTER TABLE library_books ADD COLUMN position_sync_initialized INTEGER NOT NULL DEFAULT 0");
                            database.execSQL(
                                    "UPDATE library_books "
                                            + "SET position_updated_at_epoch_ms = last_opened_at_epoch_ms, "
                                            + "position_updated_by = NULL, "
                                            + "position_sync_initialized = 1 "
                                            + "WHERE locator_json IS NOT NULL");
                            database.execSQL("ALTER TABLE app_settings ADD COLUMN updated_by TEXT NULL");
                            database.execSQL("ALTER TABLE app_settings ADD COLUMN preferred_font_family TEXT NULL");
                        }
                    }
            }, LeafDatabaseMigrations.MAIN_SCHEMA_VERSION, nowMs);
        }
    }

    private static final class BindingsDbHelper extends SQLiteOpenHelper {
        BindingsDbHelper(Context context, String absolutePath) {
            super(context, absolutePath, null, LeafDatabaseMigrations.BINDINGS_SCHEMA_VERSION);
        }

        @Override
        public void onConfigure(SQLiteDatabase db) {
            super.onConfigure(db);
            db.setForeignKeyConstraintsEnabled(true);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            applyAllMigrations(db);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            applyAllMigrations(db);
        }

        @Override
        public void onOpen(SQLiteDatabase db) {
            super.onOpen(db);
            db.setForeignKeyConstraintsEnabled(true);
        }

        private void applyAllMigrations(SQLiteDatabase db) {
            long nowMs = System.currentTimeMillis();
            LeafDatabaseMigrations.applyMigrations(db, new LeafDatabaseMigrations.Migration[] {
                    new LeafDatabaseMigrations.Migration() {
                        @Override
                        public int version() {
                            return 1;
                        }

                        @Override
                        public void apply(SQLiteDatabase database) {
                            database.execSQL(
                                    "CREATE TABLE IF NOT EXISTS device_uri_bindings ("
                                            + "book_id TEXT PRIMARY KEY, "
                                            + "document_uri TEXT NOT NULL UNIQUE, "
                                            + "provider_authority TEXT NOT NULL, "
                                            + "grant_persisted INTEGER NOT NULL, "
                                            + "bound_at_epoch_ms INTEGER NOT NULL"
                                            + ")");
                            database.execSQL(
                                    "CREATE INDEX IF NOT EXISTS idx_device_uri_bindings_uri "
                                            + "ON device_uri_bindings(document_uri)");
                        }
                    }
            }, nowMs);
        }
    }
}