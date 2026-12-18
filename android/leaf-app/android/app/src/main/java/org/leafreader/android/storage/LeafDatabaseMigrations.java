package org.leafreader.android.storage;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.util.Locale;
import java.util.Objects;

/**
 * Explicit, versioned SQLite migrations for Leaf Android stores.
 *
 * <p>Each database keeps a {@code schema_migrations(version INTEGER PRIMARY KEY, applied_at INTEGER NOT NULL)}
 * table. Migrations are applied in order inside the caller's transaction.
 */
public final class LeafDatabaseMigrations {

    public static final int SCHEMA_VERSION = 1;
    public static final int MAIN_SCHEMA_VERSION = 2;
    public static final int BINDINGS_SCHEMA_VERSION = 1;

    private LeafDatabaseMigrations() {
    }

    public interface Migration {
        int version();

        void apply(SQLiteDatabase db);
    }

    public static void ensureSchemaMigrationsTable(SQLiteDatabase db) {
        Objects.requireNonNull(db, "db");
        db.execSQL(
                "CREATE TABLE IF NOT EXISTS schema_migrations ("
                        + "version INTEGER PRIMARY KEY, "
                        + "applied_at INTEGER NOT NULL"
                        + ")");
    }

    public static int currentVersion(SQLiteDatabase db) {
        Objects.requireNonNull(db, "db");
        ensureSchemaMigrationsTable(db);
        Cursor cursor = db.rawQuery("SELECT MAX(version) FROM schema_migrations", null);
        try {
            if (!cursor.moveToFirst() || cursor.isNull(0)) {
                return 0;
            }
            return cursor.getInt(0);
        } finally {
            cursor.close();
        }
    }

    public static void applyMigrations(SQLiteDatabase db, Migration[] migrations, long nowMs) {
        applyMigrations(db, migrations, SCHEMA_VERSION, nowMs);
    }

    public static void applyMigrations(SQLiteDatabase db, Migration[] migrations, int targetSchemaVersion, long nowMs) {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(migrations, "migrations");
        if (nowMs < 0L) {
            throw new IllegalArgumentException("nowMs must be >= 0");
        }
        ensureSchemaMigrationsTable(db);
        int current = currentVersion(db);
        for (Migration migration : migrations) {
            Objects.requireNonNull(migration, "migration");
            int version = migration.version();
            if (version <= 0) {
                throw new IllegalStateException("Migration version must be positive");
            }
            if (version <= current) {
                continue;
            }
            if (version != current + 1) {
                throw new IllegalStateException(String.format(Locale.US,
                        "Missing migration: current=%d next=%d", Integer.valueOf(current), Integer.valueOf(version)));
            }
            migration.apply(db);
            db.execSQL(
                    "INSERT INTO schema_migrations(version, applied_at) VALUES(?, ?)",
                    new Object[] { Integer.valueOf(version), Long.valueOf(nowMs) });
            current = version;
        }
        if (current != targetSchemaVersion) {
            throw new IllegalStateException(String.format(Locale.US,
                    "Schema version mismatch after migration: current=%d target=%d",
                    Integer.valueOf(current), Integer.valueOf(targetSchemaVersion)));
        }
    }
}