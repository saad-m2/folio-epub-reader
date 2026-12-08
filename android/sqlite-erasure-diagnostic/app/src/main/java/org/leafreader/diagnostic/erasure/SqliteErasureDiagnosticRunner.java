package org.leafreader.diagnostic.erasure;

import android.content.Context;
import android.os.Build;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.leafreader.spike.sourceaccess.erasure.ActiveSessionHandle;
import org.leafreader.spike.sourceaccess.erasure.ErasureRecord;
import org.leafreader.spike.sourceaccess.erasure.ImportOutcome;
import org.leafreader.spike.sourceaccess.erasure.SessionKind;
import org.leafreader.spike.sourceaccess.erasure.SessionWriteOutcome;
import org.leafreader.spike.sourceaccess.erasure.SourceLifecycleCoordinator;
import org.leafreader.spike.sourceaccess.erasure.SqliteTransactionalLibraryStore;
import org.leafreader.spike.sourceaccess.erasure.TransactionalStoreBackend;
import org.leafreader.spike.sourceaccess.identity.BoundedSha256Fingerprinter;
import org.leafreader.spike.sourceaccess.identity.ContentFingerprint;
import org.leafreader.spike.sourceaccess.identity.FingerprintResult;

/**
 * Deterministic on-device diagnostic for the A02 SQLite erasure/lifecycle proof.
 *
 * <p>All inputs are synthetic in-memory values. No disk I/O outside private app storage, no
 * logging, no network, no permissions, and no sensitive values are emitted.
 */
final class SqliteErasureDiagnosticRunner {
    private static final List<String> EXPECTED_CHECKS = Arrays.asList(
            "sqlite_import_persisted_baseline",
            "sqlite_erasure_removes_record_and_invalidates_active_sessions",
            "sqlite_atomic_rollback_on_failure",
            "sqlite_reopen_drops_active_sessions_and_retains_persisted_state",
            "sqlite_identical_byte_reimport_restarts_at_zero_percent",
            "sqlite_replacement_confirm_and_collision_guards",
            "sqlite_cleanup_leaves_zero_files");

    private static final String BOOK_ID = "book-1";
    private static final String BOOK_ID_2 = "book-2";
    private static final String DOC_URI = "content://org.leafreader.test.controlled/document/book-1";
    private static final String DOC_URI_2 = "content://org.leafreader.test.controlled/document/book-2";
    private static final String DOC_URI_3 = "content://org.leafreader.test.controlled/document/book-3";
    private static final String AUTHORITY = "org.leafreader.test.controlled";
    private static final String PKG_HINT = "urn:uuid:pkg-1";
    private static final String PKG_HINT_2 = "urn:uuid:pkg-2";
    private static final String LOCATOR = "epubcfi(/6/2[chap1]!/4/1:0)";

    private final Context context;

    SqliteErasureDiagnosticRunner(Context context) {
        this.context = context.getApplicationContext();
    }

    static final class CheckLine {
        final String id;
        final boolean passed;
        final String detail;

        CheckLine(String id, boolean passed, String detail) {
            this.id = id;
            this.passed = passed;
            this.detail = detail;
        }

        String format() {
            return (passed ? "PASS " : "FAIL ") + id + ": " + detail;
        }
    }

    static final class RunReport {
        final int apiLevel;
        final List<CheckLine> checks;
        final int passedCount;
        final int privateFileCount;
        final int dbFileCount;

        RunReport(int apiLevel, List<CheckLine> checks, int privateFileCount, int dbFileCount) {
            this.apiLevel = apiLevel;
            this.privateFileCount = privateFileCount;
            this.dbFileCount = dbFileCount;
            List<CheckLine> reported = new ArrayList<CheckLine>(checks);
            int count = 0;
            for (int i = 0; i < EXPECTED_CHECKS.size(); i++) {
                String id = EXPECTED_CHECKS.get(i);
                int matches = 0;
                boolean passed = false;
                for (int j = 0; j < checks.size(); j++) {
                    CheckLine line = checks.get(j);
                    if (id.equals(line.id)) {
                        matches++;
                        passed = line.passed;
                    }
                }
                if (matches == 0) {
                    reported.add(new CheckLine(id, false, "not executed"));
                } else if (matches == 1 && passed) {
                    count++;
                }
            }
            this.checks = java.util.Collections.unmodifiableList(reported);
            this.passedCount = count;
        }

        boolean allPassed() {
            return passedCount == EXPECTED_CHECKS.size() && checks.size() == EXPECTED_CHECKS.size();
        }

        String summaryLine() {
            return "STATUS: " + (allPassed() ? "PASS" : "FAIL")
                    + " (" + passedCount + "/" + EXPECTED_CHECKS.size() + ", API " + apiLevel + ")";
        }

        String formattedBody() {
            StringBuilder sb = new StringBuilder();
            sb.append("Android API: ").append(apiLevel).append('\n');
            sb.append("Scope: disposable A02 SQLite erasure/lifecycle runtime check\n");
            sb.append("Data: synthetic in-memory inputs only (no network, no source EPUB I/O)\n\n");
            for (int i = 0; i < checks.size(); i++) {
                sb.append(i + 1).append(". ").append(checks.get(i).format()).append('\n');
            }
            sb.append("\nPRIVATE_FILES: ").append(privateFileCount).append('\n');
            sb.append("DB_FILES: ").append(dbFileCount);
            return sb.toString();
        }
    }

    RunReport runAll() {
        purgeStorage();
        List<CheckLine> checks = new ArrayList<CheckLine>();
        try {
            checks.add(checkImportPersistedBaseline());
            checks.add(checkErasureRemovesRecordAndInvalidatesActiveSessions());
            checks.add(checkAtomicRollbackOnFailure());
            checks.add(checkReopenDropsActiveSessionsRetainsState());
            checks.add(checkIdenticalByteReimportStartsAtZero());
            checks.add(checkReplacementConfirmAndCollisionGuards());
            checks.add(checkCleanupLeavesZeroFiles());
        } catch (RuntimeException e) {
            // Missing checks are reported by RunReport.
        } finally {
            bestEffortPurge();
        }
        return new RunReport(Build.VERSION.SDK_INT, checks, countPrivateFiles(), countDbFiles());
    }
    // ---------------------------------------------------------------------
    // Check 1
    // ---------------------------------------------------------------------

    private CheckLine checkImportPersistedBaseline() {
        final String id = "sqlite_import_persisted_baseline";
        SqliteTransactionalLibraryStore store = null;
        try {
            purgeStorage();
            store = new SqliteTransactionalLibraryStore(context);
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store);
            ContentFingerprint fp = fingerprint("identical-bytes-v1");

            ImportOutcome imported = coordinator.importBook(BOOK_ID, DOC_URI, AUTHORITY, fp, PKG_HINT);
            boolean importOk = imported.status() == ImportOutcome.Status.CREATED_FRESH;

            ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
            SessionWriteOutcome write = coordinator.commitLocatorWrite(reader, LOCATOR, 42);
            boolean writeOk = write == SessionWriteOutcome.ACCEPTED;

            store.closeAndReopen();
            ErasureRecord afterReopen = store.getRecord(BOOK_ID);
            boolean persisted = afterReopen != null
                    && afterReopen.progressPercent() == 42
                    && LOCATOR.equals(afterReopen.savedLocator())
                    && DOC_URI.equals(afterReopen.documentUri())
                    && fp.sha256Hex().equals(afterReopen.contentSha256())
                    && PKG_HINT.equals(afterReopen.packageIdHint())
                    && !afterReopen.hasCachedCover()
                    && afterReopen.accessGeneration() == 1L;

            boolean ok = importOk && writeOk && persisted;
            String detail = "import=" + imported.status().name()
                    + " write=" + write.name()
                    + " persistedRow=" + (afterReopen != null)
                    + " progress=" + (afterReopen == null ? "null" : String.valueOf(afterReopen.progressPercent()))
                    + " locator=" + (afterReopen != null && afterReopen.savedLocator() != null)
                    + " rowCount=" + store.records().size();
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            closeQuietly(store);
            purgeStorage();
        }
    }

    // ---------------------------------------------------------------------
    // Check 2
    // ---------------------------------------------------------------------

    private CheckLine checkErasureRemovesRecordAndInvalidatesActiveSessions() {
        final String id = "sqlite_erasure_removes_record_and_invalidates_active_sessions";
        SqliteTransactionalLibraryStore store = null;
        try {
            purgeStorage();
            store = new SqliteTransactionalLibraryStore(context);
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store);
            ContentFingerprint fp = fingerprint("identical-bytes-v1");

            coordinator.importBook(BOOK_ID, DOC_URI, AUTHORITY, fp, PKG_HINT);
            ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
            ActiveSessionHandle export = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);

            boolean removed = coordinator.removeFromLeaf(BOOK_ID, true);
            boolean recordGone = store.getRecord(BOOK_ID) == null;
            boolean rowCountZero = store.records().isEmpty();
            boolean sessionsGone = store.sessionsForBook(BOOK_ID).isEmpty();

            SessionWriteOutcome staleLocator = coordinator.commitLocatorWrite(reader, LOCATOR, 99);
            SessionWriteOutcome staleTranslation = coordinator.commitTranslationResult(export);

            boolean ok = removed
                    && recordGone
                    && rowCountZero
                    && sessionsGone
                    && staleLocator == SessionWriteOutcome.REJECTED_STALE_SESSION
                    && staleTranslation == SessionWriteOutcome.REJECTED_STALE_SESSION
                    && store.getRecord(BOOK_ID) == null;

            String detail = "removed=" + removed
                    + " rowCount=" + store.records().size()
                    + " sessionsRemaining=" + store.sessionsForBook(BOOK_ID).size()
                    + " staleLocator=" + staleLocator.name()
                    + " staleTranslation=" + staleTranslation.name();
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            closeQuietly(store);
            purgeStorage();
        }
    }
    // ---------------------------------------------------------------------
    // Check 3
    // ---------------------------------------------------------------------

    private CheckLine checkAtomicRollbackOnFailure() {
        final String id = "sqlite_atomic_rollback_on_failure";
        SqliteTransactionalLibraryStore store = null;
        try {
            purgeStorage();
            store = new SqliteTransactionalLibraryStore(context);
            ContentFingerprint fp = fingerprint("identical-bytes-v1");

            // Part A: explicit rollback discards DB row + staged session changes.
            ErasureRecord r1 = new ErasureRecord(
                    BOOK_ID, DOC_URI, AUTHORITY, fp.sha256Hex(), PKG_HINT, false, null, 0, 1L);
            ActiveSessionHandle s1 = new ActiveSessionHandle(
                    "session-r1", BOOK_ID, SessionKind.READER, 1L, fp.sha256Hex());
            TransactionalStoreBackend.Transaction tx1 = store.beginTransaction();
            tx1.putRecord(r1);
            tx1.putSession(s1);
            tx1.rollback();

            boolean rollbackRowAbsent = store.getRecord(BOOK_ID) == null;
            boolean rollbackSessionAbsent = store.getSession("session-r1") == null;
            boolean rollbackCountZero = store.records().isEmpty();

            // Seed a committed baseline row for the constraint-failure case.
            ErasureRecord seeded = new ErasureRecord(
                    BOOK_ID, DOC_URI, AUTHORITY, fp.sha256Hex(), PKG_HINT, true, LOCATOR, 42, 1L);
            TransactionalStoreBackend.Transaction seedTx = store.beginTransaction();
            seedTx.putRecord(seeded);
            seedTx.commit();

            // Part B: unique-constraint failure then rollback leaves no partial state.
            ErasureRecord r2 = new ErasureRecord(
                    BOOK_ID_2, DOC_URI_2, AUTHORITY, fp.sha256Hex(), PKG_HINT_2, false, null, 0, 1L);
            ActiveSessionHandle s2 = new ActiveSessionHandle(
                    "session-r2", BOOK_ID_2, SessionKind.READER, 1L, fp.sha256Hex());
            ErasureRecord conflicting = new ErasureRecord(
                    "book-conflict", DOC_URI, AUTHORITY, fp.sha256Hex(), "urn:uuid:pkg-conflict",
                    false, null, 0, 1L);

            boolean constraintThrown = false;
            TransactionalStoreBackend.Transaction tx2 = store.beginTransaction();
            try {
                tx2.putRecord(r2);
                tx2.putSession(s2);
                tx2.putRecord(conflicting); // violates UNIQUE(document_uri) against seeded/r2 in tx
            } catch (RuntimeException e) {
                constraintThrown = true;
                try {
                    tx2.rollback();
                } catch (RuntimeException ignored) {
                    // rollback is best-effort after a failed DB operation
                }
            }
            if (!constraintThrown) {
                try {
                    tx2.rollback();
                } catch (RuntimeException ignored) {
                    // ensure tx is closed
                }
            }

            ErasureRecord seededAfter = store.getRecord(BOOK_ID);
            boolean seededIntact = seededAfter != null
                    && seededAfter.progressPercent() == 42
                    && LOCATOR.equals(seededAfter.savedLocator())
                    && seededAfter.hasCachedCover()
                    && DOC_URI.equals(seededAfter.documentUri());
            boolean r2Absent = store.getRecord(BOOK_ID_2) == null;
            boolean conflictAbsent = store.getRecord("book-conflict") == null;
            boolean s2Absent = store.getSession("session-r2") == null;
            boolean onlySeededRemains = store.records().size() == 1;

            boolean ok = rollbackRowAbsent
                    && rollbackSessionAbsent
                    && rollbackCountZero
                    && constraintThrown
                    && seededIntact
                    && r2Absent
                    && conflictAbsent
                    && s2Absent
                    && onlySeededRemains;

            String detail = "explicitRollbackRowAbsent=" + rollbackRowAbsent
                    + " explicitRollbackSessionAbsent=" + rollbackSessionAbsent
                    + " constraintThrown=" + constraintThrown
                    + " seededIntact=" + seededIntact
                    + " r2Absent=" + r2Absent
                    + " conflictAbsent=" + conflictAbsent
                    + " s2Absent=" + s2Absent
                    + " rowCount=" + store.records().size();
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            closeQuietly(store);
            purgeStorage();
        }
    }

    // ---------------------------------------------------------------------
    // Check 4
    // ---------------------------------------------------------------------

    private CheckLine checkReopenDropsActiveSessionsRetainsState() {
        final String id = "sqlite_reopen_drops_active_sessions_and_retains_persisted_state";
        SqliteTransactionalLibraryStore store = null;
        try {
            purgeStorage();
            store = new SqliteTransactionalLibraryStore(context);
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store);
            ContentFingerprint fp = fingerprint("identical-bytes-v1");

            coordinator.importBook(BOOK_ID, DOC_URI, AUTHORITY, fp, PKG_HINT);
            ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
            SessionWriteOutcome write = coordinator.commitLocatorWrite(reader, LOCATOR, 55);
            boolean writeOk = write == SessionWriteOutcome.ACCEPTED;

            // Session still active before reopen.
            boolean sessionActiveBefore = store.getSession(reader.sessionId()) != null;

            store.closeAndReopen();

            ErasureRecord after = store.getRecord(BOOK_ID);
            boolean recordPersisted = after != null
                    && after.progressPercent() == 55
                    && LOCATOR.equals(after.savedLocator())
                    && fp.sha256Hex().equals(after.contentSha256());
            boolean sessionDropped = store.getSession(reader.sessionId()) == null
                    && store.sessionsForBook(BOOK_ID).isEmpty();

            boolean ok = writeOk && sessionActiveBefore && recordPersisted && sessionDropped;
            String detail = "write=" + write.name()
                    + " sessionActiveBefore=" + sessionActiveBefore
                    + " recordPersisted=" + (after != null)
                    + " sessionDropped=" + sessionDropped
                    + " rowCount=" + store.records().size();
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            closeQuietly(store);
            purgeStorage();
        }
    }
    // ---------------------------------------------------------------------
    // Check 5
    // ---------------------------------------------------------------------

    private CheckLine checkIdenticalByteReimportStartsAtZero() {
        final String id = "sqlite_identical_byte_reimport_restarts_at_zero_percent";
        SqliteTransactionalLibraryStore store = null;
        try {
            purgeStorage();
            store = new SqliteTransactionalLibraryStore(context);
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store);
            ContentFingerprint fp = fingerprint("identical-bytes-v1");

            coordinator.importBook(BOOK_ID, DOC_URI, AUTHORITY, fp, PKG_HINT);
            ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
            SessionWriteOutcome write = coordinator.commitLocatorWrite(reader, LOCATOR, 75);
            boolean writeOk = write == SessionWriteOutcome.ACCEPTED;

            boolean removed = coordinator.removeFromLeaf(BOOK_ID, true);
            store.closeAndReopen();

            ImportOutcome reimport = coordinator.importBook(BOOK_ID, DOC_URI, AUTHORITY, fp, PKG_HINT);
            ErasureRecord fresh = store.getRecord(BOOK_ID);

            boolean freshOk = reimport.status() == ImportOutcome.Status.CREATED_FRESH
                    && fresh != null
                    && fresh.progressPercent() == 0
                    && fresh.savedLocator() == null
                    && !fresh.hasCachedCover()
                    && fresh.accessGeneration() == 1L
                    && fp.sha256Hex().equals(fresh.contentSha256())
                    && DOC_URI.equals(fresh.documentUri());

            boolean ok = writeOk && removed && freshOk;
            String detail = "write=" + write.name()
                    + " removed=" + removed
                    + " reimport=" + reimport.status().name()
                    + " progress=" + (fresh == null ? "null" : String.valueOf(fresh.progressPercent()))
                    + " locatorNull=" + (fresh != null && fresh.savedLocator() == null)
                    + " cover=" + (fresh != null && fresh.hasCachedCover())
                    + " generation=" + (fresh == null ? "null" : String.valueOf(fresh.accessGeneration()));
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            closeQuietly(store);
            purgeStorage();
        }
    }

    // ---------------------------------------------------------------------
    // Check 6
    // ---------------------------------------------------------------------

    private CheckLine checkReplacementConfirmAndCollisionGuards() {
        final String id = "sqlite_replacement_confirm_and_collision_guards";
        SqliteTransactionalLibraryStore store = null;
        try {
            purgeStorage();
            store = new SqliteTransactionalLibraryStore(context);
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store);
            ContentFingerprint fp1 = fingerprint("identical-bytes-v1");
            ContentFingerprint fp2 = fingerprint("changed-bytes-v2");
            ContentFingerprint fp3 = fingerprint("changed-bytes-v3");

            coordinator.importBook(BOOK_ID, DOC_URI, AUTHORITY, fp1, PKG_HINT);
            ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
            coordinator.commitLocatorWrite(reader, LOCATOR, 60);
            // Mark cover via direct store transaction (coordinator has no cover API).
            ErasureRecord current = store.getRecord(BOOK_ID);
            if (current == null) {
                return new CheckLine(id, false, "missing seeded record");
            }
            TransactionalStoreBackend.Transaction coverTx = store.beginTransaction();
            coverTx.putRecord(current.withCover(true));
            coverTx.commit();

            // Fingerprint/surface mismatch rejection.
            ImportOutcome mismatch = coordinator.confirmReplacement(
                    BOOK_ID,
                    "content://org.leafreader.test.controlled/document/unrelated",
                    AUTHORITY,
                    fp2,
                    "urn:uuid:unrelated",
                    true);
            ErasureRecord afterMismatch = store.getRecord(BOOK_ID);
            boolean mismatchOk = mismatch.status() == ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH
                    && afterMismatch != null
                    && afterMismatch.progressPercent() == 60
                    && LOCATOR.equals(afterMismatch.savedLocator())
                    && afterMismatch.hasCachedCover()
                    && fp1.sha256Hex().equals(afterMismatch.contentSha256());

            // Cross-book URI collision rejection.
            coordinator.importBook(BOOK_ID_2, DOC_URI_2, AUTHORITY, fp2, PKG_HINT_2);
            ImportOutcome uriCollision = coordinator.confirmReplacement(
                    BOOK_ID, DOC_URI_2, AUTHORITY, fp3, PKG_HINT, true);
            boolean uriCollisionOk = uriCollision.status() == ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH
                    && store.getRecord(BOOK_ID_2) != null;

            // Cross-book packageIdHint collision rejection.
            ImportOutcome hintCollision = coordinator.confirmReplacement(
                    BOOK_ID, DOC_URI_3, AUTHORITY, fp3, PKG_HINT_2, true);
            boolean hintCollisionOk = hintCollision.status() == ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH
                    && store.getRecord(BOOK_ID_2) != null;

            // Confirmed replacement resets progress/locator/cover and bumps generation.
            ImportOutcome replaced = coordinator.confirmReplacement(
                    BOOK_ID, DOC_URI, AUTHORITY, fp2, PKG_HINT, true);
            ErasureRecord afterReplace = store.getRecord(BOOK_ID);
            boolean replacedOk = replaced.status() == ImportOutcome.Status.REPLACED_FRESH
                    && afterReplace != null
                    && afterReplace.progressPercent() == 0
                    && afterReplace.savedLocator() == null
                    && !afterReplace.hasCachedCover()
                    && fp2.sha256Hex().equals(afterReplace.contentSha256())
                    && afterReplace.accessGeneration() == 2L
                    && store.sessionsForBook(BOOK_ID).isEmpty();

            boolean ok = mismatchOk && uriCollisionOk && hintCollisionOk && replacedOk;
            String detail = "mismatch=" + mismatch.status().name()
                    + " uriCollision=" + uriCollision.status().name()
                    + " hintCollision=" + hintCollision.status().name()
                    + " replaced=" + replaced.status().name()
                    + " progressAfterReplace=" + (afterReplace == null ? "null" : String.valueOf(afterReplace.progressPercent()))
                    + " generationAfterReplace=" + (afterReplace == null ? "null" : String.valueOf(afterReplace.accessGeneration()));
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            closeQuietly(store);
            purgeStorage();
        }
    }

    // ---------------------------------------------------------------------
    // Check 7
    // ---------------------------------------------------------------------

    private CheckLine checkCleanupLeavesZeroFiles() {
        final String id = "sqlite_cleanup_leaves_zero_files";
        SqliteTransactionalLibraryStore store = null;
        try {
            purgeStorage();
            store = new SqliteTransactionalLibraryStore(context);
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store);
            ContentFingerprint fp = fingerprint("identical-bytes-v1");
            coordinator.importBook(BOOK_ID, DOC_URI, AUTHORITY, fp, PKG_HINT);

            store.deleteDatabaseCompletely();
            store = null;
            purgePrivateFiles();

            int dbFiles = countDbFiles();
            int privateFiles = countPrivateFiles();
            boolean ok = dbFiles == 0 && privateFiles == 0;
            String detail = "dbFiles=" + dbFiles + " privateFiles=" + privateFiles;
            return new CheckLine(id, ok, detail);
        } catch (RuntimeException e) {
            return new CheckLine(id, false, "unexpected error");
        } finally {
            closeQuietly(store);
            bestEffortPurge();
        }
    }
    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private void purgeStorage() {
        purgeDatabases();
        purgePrivateFiles();
    }

    private void bestEffortPurge() {
        try {
            purgeStorage();
        } catch (RuntimeException ignored) {
            // Best-effort cleanup for a disposable diagnostic.
        }
    }

    private void purgeDatabases() {
        // Use the platform API first, then remove any residual sidecar files.
        try {
            context.deleteDatabase(SqliteTransactionalLibraryStore.DATABASE_NAME);
        } catch (RuntimeException ignored) {
            // Fall through to manual cleanup.
        }
        File databasesDir = new File(context.getApplicationInfo().dataDir, "databases");
        if (!databasesDir.exists() || !databasesDir.isDirectory()) {
            return;
        }
        File[] children = databasesDir.listFiles();
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.length; i++) {
            File child = children[i];
            String name = child.getName();
            if (name.startsWith(SqliteTransactionalLibraryStore.DATABASE_NAME)) {
                deleteRecursively(child);
            }
        }
    }

    private void purgePrivateFiles() {
        File filesDir = context.getFilesDir();
        if (filesDir == null || !filesDir.exists() || !filesDir.isDirectory()) {
            return;
        }
        File[] children = filesDir.listFiles();
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.length; i++) {
            deleteRecursively(children[i]);
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    deleteRecursively(children[i]);
                }
            }
        }
        if (file.exists() && !file.delete()) {
            // Best-effort only; diagnostic reports residual counts.
            file.delete();
        }
    }

    private int countDbFiles() {
        File databasesDir = new File(context.getApplicationInfo().dataDir, "databases");
        return countFilesInDir(databasesDir);
    }

    private int countPrivateFiles() {
        return countFilesInDir(context.getFilesDir());
    }

    private static int countFilesInDir(File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) {
            return 0;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < children.length; i++) {
            File child = children[i];
            if (child.isDirectory()) {
                count += countFilesInDir(child);
            } else {
                count++;
            }
        }
        return count;
    }

    private static void closeQuietly(SqliteTransactionalLibraryStore store) {
        if (store == null) {
            return;
        }
        try {
            store.deleteDatabaseCompletely();
        } catch (RuntimeException ignored) {
            // Best-effort cleanup.
        }
    }

    private static ContentFingerprint fingerprint(String content) {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(1024, 16);
        FingerprintResult result = fingerprinter.fingerprint(
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        if (!result.isOk() || result.fingerprint() == null) {
            throw new IllegalStateException("fingerprint failed: " + result.status());
        }
        return result.fingerprint();
    }
}