package org.leafreader.spike.sourceaccess.erasure;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import org.leafreader.spike.sourceaccess.AccessClassifier;
import org.leafreader.spike.sourceaccess.AccessObservation;
import org.leafreader.spike.sourceaccess.AccessState;
import org.leafreader.spike.sourceaccess.ControlledClassifierTestBridge;
import org.leafreader.spike.sourceaccess.EvidenceKind;
import org.leafreader.spike.sourceaccess.identity.BoundedSha256Fingerprinter;
import org.leafreader.spike.sourceaccess.identity.ContentFingerprint;
import org.leafreader.spike.sourceaccess.identity.FingerprintResult;

/**
 * Executable JVM tests for the A02 transactional erasure / session lifecycle proof.
 */
public final class TransactionalErasureTest {

    private static final String TEST_AUTHORITY = "org.leafreader.test.controlled";
    private static final String TEST_URI = "content://org.leafreader.test.controlled/document/book-1";
    private static final String REAL_AUTHORITY = "com.android.externalstorage.documents";
    private static final String REAL_URI = "content://com.android.externalstorage.documents/document/book-1";
    private static final String BOOK_ID = "book-1";
    private static final String BOOK_ID_2 = "book-2";
    private static final String PKG_HINT = "urn:uuid:pkg-1";

    private static int passed;
    private static int failed;

    private TransactionalErasureTest() {
    }

    public static void main(String[] args) {
        run("default classifier refuses erasure even on unanimous authoritative deletion",
                TransactionalErasureTest::defaultClassifierRefusesErasure);
        run("ambiguous/unavailable/permission-loss/stale/future/contradictory evidence preserves record/cover/progress",
                TransactionalErasureTest::nonDeletionEvidencePreserves);
        run("controlled classifier unanimous authoritative deletion erases atomically and invalidates sessions",
                TransactionalErasureTest::controlledDeletionErasesAtomically);
        run("mid-transaction commit failure rolls back erasure cleanly",
                TransactionalErasureTest::commitFailureRollsBackErasure);
        run("restart snapshot drops sessions and re-import of identical bytes starts at 0%",
                TransactionalErasureTest::restartAndReimportStartsFresh);
        run("duplicate identical-byte re-import preserves progress; changed bytes require confirmation and invalidate sessions",
                TransactionalErasureTest::duplicatePreservesAndReplacementResets);
        run("manual removeFromLeaf requires confirmation, invalidates sessions, rejects stale writes, and re-import starts at 0%",
                TransactionalErasureTest::manualRemoveRequiresConfirmation);
        run("wrong session kind is rejected and active translation commit succeeds without persisting text",
                TransactionalErasureTest::sessionKindMismatchAndActiveTranslationCommit);
        run("distinct-URI packageIdHint collision requires confirmation and confirmReplacement guards collision surfaces",
                TransactionalErasureTest::distinctUriPackageHintCollisionAndReplacementGuards);
        run("existing URI whose bytes change to match another book still requires replacement confirmation",
                TransactionalErasureTest::existingUriChangedToAnotherBooksBytesNeedsConfirmation);
        run("snapshot restore drops still-active sessions on live records and rejects pre-restart handles",
                TransactionalErasureTest::snapshotRestoreDropsActiveSessionsOnLiveRecord);
        run("redacted toString does not leak uri, locator, bookId, or paths",
                TransactionalErasureTest::redactedToString);

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void defaultClassifierRefusesErasure() {
        InMemoryTransactionalLibraryStore store = new InMemoryTransactionalLibraryStore();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store);
        ContentFingerprint fp = fingerprint("identical-bytes-v1");

        ImportOutcome imported = coordinator.importBook(BOOK_ID, TEST_URI, TEST_AUTHORITY, fp, PKG_HINT);
        assertEquals(ImportOutcome.Status.CREATED_FRESH, imported.status(), "import status");

        setCoverAndProgress(coordinator, store, BOOK_ID, "epubcfi(/6/2[chap1]!/4/1:0)", 42);
        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
        ActiveSessionHandle translator = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);

        RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L)));

        assertEquals(RevalidationOutcome.Status.PRESERVED, outcome.status(), "outcome status");
        assertNotNull(outcome.decision(), "decision");
        assertEquals(AccessState.TEMPORARILY_UNAVAILABLE, outcome.decision().state(), "state");
        assertTrue(outcome.decision().preserveRecord(), "preserveRecord");
        assertTrue(!outcome.decision().eraseRecordAndProgress(), "eraseRecordAndProgress");

        ErasureRecord record = store.getRecord(BOOK_ID);
        assertNotNull(record, "record preserved");
        assertTrue(record.hasCachedCover(), "cover preserved");
        assertEquals(Integer.valueOf(42), Integer.valueOf(record.progressPercent()), "progress preserved");
        assertEquals("epubcfi(/6/2[chap1]!/4/1:0)", record.savedLocator(), "locator preserved");
        assertEquals(1L, record.accessGeneration(), "generation unchanged");
        assertNotNull(store.getSession(reader.sessionId()), "reader session preserved");
        assertNotNull(store.getSession(translator.sessionId()), "translation session preserved");

        // A real-provider authority is also refused by default classifier.
        InMemoryTransactionalLibraryStore realStore = new InMemoryTransactionalLibraryStore();
        SourceLifecycleCoordinator realCoordinator = new SourceLifecycleCoordinator(realStore);
        realCoordinator.importBook(BOOK_ID, REAL_URI, REAL_AUTHORITY, fp, PKG_HINT);
        RevalidationOutcome realOutcome = realCoordinator.revalidate(BOOK_ID, List.of(
                AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, REAL_AUTHORITY, REAL_URI, 1L)));
        assertEquals(RevalidationOutcome.Status.PRESERVED, realOutcome.status(), "real preserved");
        assertEquals(AccessState.TEMPORARILY_UNAVAILABLE, realOutcome.decision().state(), "real state");
        assertNotNull(realStore.getRecord(BOOK_ID), "real record preserved");
    }
    private static void nonDeletionEvidencePreserves() {
        EvidenceKind[] ambiguous = new EvidenceKind[] {
                EvidenceKind.NULL_RESULT,
                EvidenceKind.FILE_NOT_FOUND,
                EvidenceKind.EXISTS_FALSE,
                EvidenceKind.MISSING_ROW,
                EvidenceKind.PROVIDER_EXCEPTION,
                EvidenceKind.OFFLINE,
                EvidenceKind.MOVED,
                EvidenceKind.UNKNOWN
        };

        AccessClassifier controlled = ControlledClassifierTestBridge.controlledClassifier();
        for (EvidenceKind kind : ambiguous) {
            InMemoryTransactionalLibraryStore store = newStoreWithProgress();
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store, controlled);
            RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                    AccessObservation.of(kind, TEST_AUTHORITY, TEST_URI, 1L)));
            assertPreserved(outcome, store, "ambiguous " + kind);
        }

        // Permission lost preserves.
        {
            InMemoryTransactionalLibraryStore store = newStoreWithProgress();
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store, controlled);
            RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                    AccessObservation.of(EvidenceKind.REVOKED_GRANT, TEST_AUTHORITY, TEST_URI, 1L)));
            assertEquals(RevalidationOutcome.Status.PRESERVED, outcome.status(), "permission lost status");
            assertEquals(AccessState.PERMISSION_LOST, outcome.decision().state(), "permission lost state");
            assertRecordIntact(store, "permission lost");
        }

        // Stale and future generation preserve.
        {
            InMemoryTransactionalLibraryStore store = newStoreWithProgress();
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store, controlled);
            RevalidationOutcome stale = coordinator.revalidate(BOOK_ID, List.of(
                    AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 0L)));
            assertPreserved(stale, store, "stale generation");
        }
        {
            InMemoryTransactionalLibraryStore store = newStoreWithProgress();
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store, controlled);
            RevalidationOutcome future = coordinator.revalidate(BOOK_ID, List.of(
                    AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 2L)));
            assertPreserved(future, store, "future generation");
        }

        // Contradictory evidence preserves.
        {
            InMemoryTransactionalLibraryStore store = newStoreWithProgress();
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store, controlled);
            RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                    AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L),
                    AccessObservation.of(EvidenceKind.READABLE, TEST_AUTHORITY, TEST_URI, 1L)));
            assertPreserved(outcome, store, "contradictory readable+deletion");
        }
        {
            InMemoryTransactionalLibraryStore store = newStoreWithProgress();
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store, controlled);
            RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                    AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L),
                    AccessObservation.of(EvidenceKind.OFFLINE, TEST_AUTHORITY, TEST_URI, 1L)));
            assertPreserved(outcome, store, "contradictory deletion+offline");
        }
        {
            InMemoryTransactionalLibraryStore store = newStoreWithProgress();
            SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(store, controlled);
            RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                    AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L),
                    AccessObservation.unowned(EvidenceKind.AUTHORITATIVE_DELETION, 1L)));
            assertPreserved(outcome, store, "contradictory unowned deletion");
        }
    }

    private static void controlledDeletionErasesAtomically() {
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());

        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
        ActiveSessionHandle translator = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);
        assertNotNull(store.getSession(reader.sessionId()), "reader active before erase");
        assertNotNull(store.getSession(translator.sessionId()), "translator active before erase");

        RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L),
                AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L)));

        assertEquals(RevalidationOutcome.Status.ERASED_CONFIRMED_DELETION, outcome.status(), "erased status");
        assertEquals(AccessState.CONFIRMED_DELETED, outcome.decision().state(), "confirmed deleted");
        assertTrue(outcome.decision().eraseRecordAndProgress(), "erase flag");
        assertNull(store.getRecord(BOOK_ID), "record erased");
        assertTrue(store.records().isEmpty(), "no records remain");
        assertNull(store.getSession(reader.sessionId()), "reader session invalidated");
        assertNull(store.getSession(translator.sessionId()), "translation session invalidated");
        assertTrue(store.sessionsForBook(BOOK_ID).isEmpty(), "no sessions for book");

        // Delayed/stale writes after erasure are rejected and never resurrect progress.
        SessionWriteOutcome locatorWrite = coordinator.commitLocatorWrite(
                reader, "epubcfi(/6/2[chap1]!/4/1:99)", 99);
        assertEquals(SessionWriteOutcome.REJECTED_STALE_SESSION, locatorWrite, "stale locator write rejected");
        SessionWriteOutcome translationWrite = coordinator.commitTranslationResult(translator);
        assertEquals(SessionWriteOutcome.REJECTED_STALE_SESSION, translationWrite, "stale translation rejected");
        assertNull(store.getRecord(BOOK_ID), "record not resurrected by stale locator write");
        assertTrue(store.records().isEmpty(), "no record resurrected by stale translation commit");

        // Repeated revalidation on missing record is safe.
        RevalidationOutcome missing = coordinator.revalidate(BOOK_ID, List.of(
                AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L)));
        assertEquals(RevalidationOutcome.Status.NO_SUCH_BOOK, missing.status(), "missing status");
    }

    private static void commitFailureRollsBackErasure() {
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
        ActiveSessionHandle translator = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);

        store.failNextCommit();
        RevalidationOutcome outcome = coordinator.revalidate(BOOK_ID, List.of(
                AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L)));

        assertEquals(RevalidationOutcome.Status.ERASE_ROLLED_BACK, outcome.status(), "rollback status");
        assertEquals(AccessState.CONFIRMED_DELETED, outcome.decision().state(), "decision still confirmed deletion");
        assertRecordIntact(store, "rollback");
        assertNotNull(store.getSession(reader.sessionId()), "reader session preserved on rollback");
        assertNotNull(store.getSession(translator.sessionId()), "translation session preserved on rollback");

        // A fresh operation still works after injected failure.
        ErasureRecord after = store.getRecord(BOOK_ID);
        assertNotNull(after, "record still present");
        ActiveSessionHandle reader2 = coordinator.openSession(BOOK_ID, SessionKind.READER);
        SessionWriteOutcome write = coordinator.commitLocatorWrite(reader2, "epubcfi(/6/4[chap2]!/2/1:0)", 55);
        assertEquals(SessionWriteOutcome.ACCEPTED, write, "write after rollback");
        assertEquals(Integer.valueOf(55), Integer.valueOf(store.getRecord(BOOK_ID).progressPercent()), "progress updated");
    }

    private static void restartAndReimportStartsFresh() {
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        coordinator.openSession(BOOK_ID, SessionKind.READER);
        coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);

        // Erase with controlled classifier.
        RevalidationOutcome erased = coordinator.revalidate(BOOK_ID, List.of(
                AccessObservation.of(EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_URI, 1L)));
        assertEquals(RevalidationOutcome.Status.ERASED_CONFIRMED_DELETION, erased.status(), "erased");

        // Simulate restart: snapshot persisted state, restore into a fresh store (drops sessions).
        StoreSnapshot snapshot = store.snapshot();
        InMemoryTransactionalLibraryStore restartedStore = new InMemoryTransactionalLibraryStore();
        restartedStore.restore(snapshot);
        SourceLifecycleCoordinator restarted = new SourceLifecycleCoordinator(
                restartedStore, ControlledClassifierTestBridge.controlledClassifier());

        assertNull(restartedStore.getRecord(BOOK_ID), "erased record not present after restart");
        assertTrue(restartedStore.records().isEmpty(), "no records after restart");
        assertTrue(restartedStore.sessionsForBook(BOOK_ID).isEmpty(), "sessions dropped after restart");

        // Re-import identical EPUB bytes fingerprinted via real BoundedSha256Fingerprinter.
        ContentFingerprint identical = fingerprint("identical-bytes-v1");
        ImportOutcome reimport = restarted.importBook(BOOK_ID, TEST_URI, TEST_AUTHORITY, identical, PKG_HINT);
        assertEquals(ImportOutcome.Status.CREATED_FRESH, reimport.status(), "re-import creates fresh");

        ErasureRecord fresh = restartedStore.getRecord(BOOK_ID);
        assertNotNull(fresh, "fresh record exists");
        assertEquals(Integer.valueOf(0), Integer.valueOf(fresh.progressPercent()), "progress reset to 0%");
        assertNull(fresh.savedLocator(), "locator is null");
        assertTrue(!fresh.hasCachedCover(), "cover not resurrected");
        assertEquals(1L, fresh.accessGeneration(), "fresh access generation");
        assertEquals(identical.sha256Hex(), fresh.contentSha256(), "fingerprint matches");
    }

    private static void duplicatePreservesAndReplacementResets() {
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());

        // Duplicate identical-byte re-import while NOT erased preserves progress.
        ContentFingerprint identical = fingerprint("identical-bytes-v1");
        ImportOutcome dup = coordinator.importBook(BOOK_ID_2, TEST_URI, TEST_AUTHORITY, identical, PKG_HINT);
        assertEquals(ImportOutcome.Status.DUPLICATE_PRESERVED, dup.status(), "duplicate preserved");
        assertEquals(BOOK_ID, dup.bookId(), "duplicate points to existing record");
        assertRecordIntact(store, "after duplicate import");

        // Changed bytes colliding by URI require confirmation.
        ContentFingerprint changed = fingerprint("changed-bytes-v2");
        ImportOutcome needsConfirm = coordinator.importBook(BOOK_ID_2, TEST_URI, TEST_AUTHORITY, changed, PKG_HINT);
        assertEquals(ImportOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, needsConfirm.status(), "needs confirmation");
        assertEquals(BOOK_ID, needsConfirm.bookId(), "collision target");
        assertRecordIntact(store, "after needs-confirmation import");

        // Open sessions then confirm replacement.
        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
        ActiveSessionHandle translator = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);

        ImportOutcome refused = coordinator.confirmReplacement(
                BOOK_ID, TEST_URI, TEST_AUTHORITY, changed, PKG_HINT, false);
        assertEquals(ImportOutcome.Status.CONFIRMATION_REQUIRED, refused.status(), "confirmation required");
        assertRecordIntact(store, "after refused confirmation");
        assertNotNull(store.getSession(reader.sessionId()), "reader still active after refused confirmation");

        store.failNextCommit();
        RuntimeException commitError = null;
        try {
            coordinator.confirmReplacement(BOOK_ID, TEST_URI, TEST_AUTHORITY, changed, PKG_HINT, true);
        } catch (RuntimeException e) {
            commitError = e;
        }
        assertNotNull(commitError, "commit failure surfaced");
        assertRecordIntact(store, "after replacement rollback");
        assertNotNull(store.getSession(reader.sessionId()), "reader preserved after replacement rollback");
        assertNotNull(store.getSession(translator.sessionId()), "translator preserved after replacement rollback");

        ImportOutcome replaced = coordinator.confirmReplacement(
                BOOK_ID, TEST_URI, TEST_AUTHORITY, changed, PKG_HINT, true);
        assertEquals(ImportOutcome.Status.REPLACED_FRESH, replaced.status(), "replaced");
        ErasureRecord after = store.getRecord(BOOK_ID);
        assertNotNull(after, "record present after replacement");
        assertEquals(Integer.valueOf(0), Integer.valueOf(after.progressPercent()), "progress reset");
        assertNull(after.savedLocator(), "locator reset");
        assertTrue(!after.hasCachedCover(), "cover reset");
        assertEquals(changed.sha256Hex(), after.contentSha256(), "fingerprint updated");
        assertEquals(2L, after.accessGeneration(), "generation incremented");
        assertTrue(store.sessionsForBook(BOOK_ID).isEmpty(), "sessions invalidated");

        // Stale session writes rejected after replacement.
        SessionWriteOutcome staleLocator = coordinator.commitLocatorWrite(reader, "epubcfi(/old)", 88);
        assertEquals(SessionWriteOutcome.REJECTED_STALE_SESSION, staleLocator, "stale locator rejected");
        SessionWriteOutcome staleTranslation = coordinator.commitTranslationResult(translator);
        assertEquals(SessionWriteOutcome.REJECTED_STALE_SESSION, staleTranslation, "stale translation rejected");
        assertEquals(Integer.valueOf(0), Integer.valueOf(store.getRecord(BOOK_ID).progressPercent()), "progress not resurrected");
    }

    private static void manualRemoveRequiresConfirmation() {
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
        ActiveSessionHandle translator = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);

        boolean refused = coordinator.removeFromLeaf(BOOK_ID, false);
        assertTrue(!refused, "removal refused without confirmation");
        assertRecordIntact(store, "record intact after refused removal");
        assertNotNull(store.getSession(reader.sessionId()), "reader intact after refused removal");

        boolean removed = coordinator.removeFromLeaf(BOOK_ID, true);
        assertTrue(removed, "removal accepted");
        assertNull(store.getRecord(BOOK_ID), "record removed");
        assertTrue(store.sessionsForBook(BOOK_ID).isEmpty(), "sessions removed");

        SessionWriteOutcome staleLocator = coordinator.commitLocatorWrite(reader, "epubcfi(/old)", 77);
        assertEquals(SessionWriteOutcome.REJECTED_STALE_SESSION, staleLocator, "stale locator after removal");
        SessionWriteOutcome staleTranslation = coordinator.commitTranslationResult(translator);
        assertEquals(SessionWriteOutcome.REJECTED_STALE_SESSION, staleTranslation, "stale translation after removal");
        assertNull(store.getRecord(BOOK_ID), "no resurrection after removal");

        // Re-import after manual removal starts at 0%.
        ContentFingerprint identical = fingerprint("identical-bytes-v1");
        ImportOutcome reimport = coordinator.importBook(BOOK_ID, TEST_URI, TEST_AUTHORITY, identical, PKG_HINT);
        assertEquals(ImportOutcome.Status.CREATED_FRESH, reimport.status(), "fresh after manual removal");
        ErasureRecord fresh = store.getRecord(BOOK_ID);
        assertNotNull(fresh, "fresh record present");
        assertEquals(Integer.valueOf(0), Integer.valueOf(fresh.progressPercent()), "fresh progress 0%");
        assertNull(fresh.savedLocator(), "fresh locator null");
        assertTrue(!fresh.hasCachedCover(), "fresh cover false");
    }

    private static void sessionKindMismatchAndActiveTranslationCommit() {
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
        ActiveSessionHandle translator = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);

        assertEquals(
                SessionWriteOutcome.REJECTED_WRONG_SESSION_KIND,
                coordinator.commitLocatorWrite(translator, "epubcfi(/wrong-kind)", 90),
                "translator cannot commit locator");
        assertRecordIntact(store, "wrong-kind locator write leaves progress intact");

        assertEquals(
                SessionWriteOutcome.REJECTED_WRONG_SESSION_KIND,
                coordinator.commitTranslationResult(reader),
                "reader cannot commit translation");

        assertEquals(
                SessionWriteOutcome.ACCEPTED,
                coordinator.commitTranslationResult(translator),
                "active translation session accepted");
        assertRecordIntact(store, "translation commit does not alter persisted record");

        assertEquals(
                SessionWriteOutcome.ACCEPTED,
                coordinator.commitLocatorWrite(reader, "epubcfi(/6/4[chap2]!/2/1:0)", 60),
                "active reader session accepted");
        assertEquals(Integer.valueOf(60), Integer.valueOf(store.getRecord(BOOK_ID).progressPercent()), "progress updated");
    }

    private static void distinctUriPackageHintCollisionAndReplacementGuards() {
        String secondUri = "content://org.leafreader.test.controlled/document/book-2";
        String thirdUri = "content://org.leafreader.test.controlled/document/book-3";
        String unrelatedUri = "content://org.leafreader.test.controlled/document/unrelated";

        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);

        ContentFingerprint changed = fingerprint("distinct-uri-same-hint-bytes");
        ImportOutcome needsConfirm = coordinator.importBook(
                BOOK_ID_2, secondUri, TEST_AUTHORITY, changed, PKG_HINT);
        assertEquals(
                ImportOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION,
                needsConfirm.status(),
                "distinct URI sharing packageIdHint requires confirmation");
        assertEquals(BOOK_ID, needsConfirm.bookId(), "collision targets existing book");
        assertRecordIntact(store, "original book intact before confirmation");

        // Unrelated URI + unrelated hint must be rejected rather than overwriting existing book.
        ImportOutcome mismatch = coordinator.confirmReplacement(
                BOOK_ID, unrelatedUri, TEST_AUTHORITY, changed, "urn:uuid:unrelated", true);
        assertEquals(
                ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH,
                mismatch.status(),
                "unrelated surface returns CONFIRMATION_FINGERPRINT_MISMATCH");
        assertRecordIntact(store, "mismatch leaves original intact");
        assertNotNull(store.getSession(reader.sessionId()), "mismatch keeps reader session active");

        // Replacing BOOK_ID onto a URI already owned by another stored book must be rejected.
        ContentFingerprint otherBookBytes = fingerprint("other-book-bytes");
        ImportOutcome createdOther = coordinator.importBook(
                BOOK_ID_2, secondUri, TEST_AUTHORITY, otherBookBytes, "urn:uuid:pkg-2");
        assertEquals(ImportOutcome.Status.CREATED_FRESH, createdOther.status(), "second book created");
        ImportOutcome crossBookCollision = coordinator.confirmReplacement(
                BOOK_ID, secondUri, TEST_AUTHORITY, changed, PKG_HINT, true);
        assertEquals(
                ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH,
                crossBookCollision.status(),
                "cross-book URI collision rejected");
        assertRecordIntact(store, "cross-book collision leaves book-1 intact");
        assertNotNull(store.getRecord(BOOK_ID_2), "cross-book collision leaves book-2 intact");

        // Valid distinct-URI replacement sharing packageIdHint succeeds and bumps generation.
        ImportOutcome replaced = coordinator.confirmReplacement(
                BOOK_ID, thirdUri, TEST_AUTHORITY, changed, PKG_HINT, true);
        assertEquals(ImportOutcome.Status.REPLACED_FRESH, replaced.status(), "hint replacement succeeds");
        ErasureRecord after = store.getRecord(BOOK_ID);
        assertNotNull(after, "replaced record present");
        assertEquals(thirdUri, after.documentUri(), "uri updated to thirdUri");
        assertEquals(Long.valueOf(2L), Long.valueOf(after.accessGeneration()), "generation bumped");
        assertEquals(
                SessionWriteOutcome.REJECTED_STALE_SESSION,
                coordinator.commitLocatorWrite(reader, "epubcfi(/stale)", 70),
                "old reader rejected after hint replacement");
    }

    private static void existingUriChangedToAnotherBooksBytesNeedsConfirmation() {
        String secondUri = "content://org.leafreader.test.controlled/document/book-2";
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        ContentFingerprint secondFp = fingerprint("book-2-bytes");
        ImportOutcome created2 = coordinator.importBook(
                BOOK_ID_2, secondUri, TEST_AUTHORITY, secondFp, "urn:uuid:pkg-2");
        assertEquals(ImportOutcome.Status.CREATED_FRESH, created2.status(), "book-2 created");

        // TEST_URI (owned by BOOK_ID with v1 bytes) now yields book-2's bytes -> must require confirmation for BOOK_ID.
        ImportOutcome reimportedAtUri1 = coordinator.importBook(
                "book-3", TEST_URI, TEST_AUTHORITY, secondFp, "urn:uuid:pkg-2");
        assertEquals(
                ImportOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION,
                reimportedAtUri1.status(),
                "existing URI content change takes precedence over duplicate bytes elsewhere");
        assertEquals(BOOK_ID, reimportedAtUri1.bookId(), "targets URI owner BOOK_ID");
        assertRecordIntact(store, "BOOK_ID intact on URI content change");
    }

    private static void snapshotRestoreDropsActiveSessionsOnLiveRecord() {
        InMemoryTransactionalLibraryStore store = newStoreWithProgress();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        ActiveSessionHandle reader = coordinator.openSession(BOOK_ID, SessionKind.READER);
        ActiveSessionHandle translator = coordinator.openSession(BOOK_ID, SessionKind.TRANSLATION);
        assertEquals(2, store.sessionsForBook(BOOK_ID).size(), "two active sessions before snapshot");

        StoreSnapshot snapshot = store.snapshot();
        InMemoryTransactionalLibraryStore restartedStore = new InMemoryTransactionalLibraryStore();
        restartedStore.restore(snapshot);
        SourceLifecycleCoordinator restarted = new SourceLifecycleCoordinator(
                restartedStore, ControlledClassifierTestBridge.controlledClassifier());

        assertRecordIntact(restartedStore, "live record survives snapshot restore");
        assertTrue(restartedStore.sessionsForBook(BOOK_ID).isEmpty(), "active sessions dropped on restore");
        assertEquals(
                SessionWriteOutcome.REJECTED_STALE_SESSION,
                restarted.commitLocatorWrite(reader, "epubcfi(/pre-restart)", 95),
                "pre-restart reader rejected after restore");
        assertEquals(
                SessionWriteOutcome.REJECTED_STALE_SESSION,
                restarted.commitTranslationResult(translator),
                "pre-restart translator rejected after restore");
        assertRecordIntact(restartedStore, "rejected pre-restart writes leave progress intact");
    }

    private static void redactedToString() {
        ContentFingerprint fp = fingerprint("identical-bytes-v1");
        ErasureRecord record = new ErasureRecord(
                "book-1",
                "content://com.example.secret/document/private.epub",
                "com.example.secret",
                fp.sha256Hex(),
                "urn:uuid:secret-package",
                true,
                "epubcfi(/6/2[secret]!/4/1:0)",
                42,
                3L);
        ActiveSessionHandle session = new ActiveSessionHandle(
                "session-secret-123",
                "book-1",
                SessionKind.READER,
                3L,
                fp.sha256Hex());
        ImportOutcome outcome = new ImportOutcome(ImportOutcome.Status.CREATED_FRESH, "book-1");

        assertNoSensitive(record.toString(), "ErasureRecord.toString");
        assertNoSensitive(session.toString(), "ActiveSessionHandle.toString");
        assertNoSensitive(outcome.toString(), "ImportOutcome.toString");
        assertTrue(!outcome.toString().contains("book-1"), "ImportOutcome.toString omits bookId");
    }
    private static InMemoryTransactionalLibraryStore newStoreWithProgress() {
        InMemoryTransactionalLibraryStore store = new InMemoryTransactionalLibraryStore();
        SourceLifecycleCoordinator coordinator = new SourceLifecycleCoordinator(
                store, ControlledClassifierTestBridge.controlledClassifier());
        ContentFingerprint fp = fingerprint("identical-bytes-v1");
        ImportOutcome imported = coordinator.importBook(BOOK_ID, TEST_URI, TEST_AUTHORITY, fp, PKG_HINT);
        if (imported.status() != ImportOutcome.Status.CREATED_FRESH) {
            throw new AssertionError("expected CREATED_FRESH but was " + imported.status());
        }
        setCoverAndProgress(coordinator, store, BOOK_ID, "epubcfi(/6/2[chap1]!/4/1:0)", 42);
        return store;
    }

    private static void setCoverAndProgress(
            SourceLifecycleCoordinator coordinator,
            InMemoryTransactionalLibraryStore store,
            String bookId,
            String locator,
            int progress) {
        ErasureRecord current = store.getRecord(bookId);
        if (current == null) {
            throw new AssertionError("missing record " + bookId);
        }
        // Update cover + progress through the store transaction to simulate real persisted state.
        TransactionalStoreBackend.Transaction tx = store.beginTransaction();
        try {
            tx.putRecord(current.withCover(true).withProgress(locator, progress));
            tx.commit();
        } catch (RuntimeException e) {
            try {
                tx.rollback();
            } catch (RuntimeException ignored) {
                // ignore
            }
            throw e;
        }
        // Sanity check the coordinator sees it.
        ErasureRecord updated = coordinator.getRecord(bookId);
        if (updated == null || !updated.hasCachedCover() || updated.progressPercent() != progress) {
            throw new AssertionError("failed to set cover/progress");
        }
    }

    private static void assertPreserved(
            RevalidationOutcome outcome,
            InMemoryTransactionalLibraryStore store,
            String label) {
        assertEquals(RevalidationOutcome.Status.PRESERVED, outcome.status(), label + " status");
        assertNotNull(outcome.decision(), label + " decision");
        assertTrue(outcome.decision().preserveRecord(), label + " preserveRecord");
        assertTrue(!outcome.decision().eraseRecordAndProgress(), label + " eraseRecordAndProgress");
        assertRecordIntact(store, label);
    }

    private static void assertRecordIntact(InMemoryTransactionalLibraryStore store, String label) {
        ErasureRecord record = store.getRecord(BOOK_ID);
        assertNotNull(record, label + " record present");
        assertTrue(record.hasCachedCover(), label + " cover preserved");
        assertEquals(Integer.valueOf(42), Integer.valueOf(record.progressPercent()), label + " progress preserved");
        assertEquals("epubcfi(/6/2[chap1]!/4/1:0)", record.savedLocator(), label + " locator preserved");
        assertEquals(Long.valueOf(1L), Long.valueOf(record.accessGeneration()), label + " generation preserved");
        assertEquals(TEST_URI, record.documentUri(), label + " uri preserved");
        assertEquals(fingerprint("identical-bytes-v1").sha256Hex(), record.contentSha256(), label + " fingerprint preserved");
    }

    private static ContentFingerprint fingerprint(String content) {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(1024, 16);
        FingerprintResult result = fingerprinter.fingerprint(
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)));
        if (!result.isOk() || result.fingerprint() == null) {
            throw new AssertionError("fingerprint failed: " + result.status());
        }
        return result.fingerprint();
    }

    private static void assertNoSensitive(String rendered, String label) {
        String[] forbidden = new String[] {
                "content://",
                "com.example.secret",
                "private.epub",
                "epubcfi",
                "secret-package",
                "session-secret-123",
                "/document/",
                "\\",
                "C:"
        };
        for (String token : forbidden) {
            if (rendered.contains(token)) {
                throw new AssertionError(label + " leaked sensitive token '" + token + "': " + rendered);
            }
        }
        // Also make sure it doesn't look like a raw URI/path.
        if (rendered.contains("://")) {
            throw new AssertionError(label + " leaked URI scheme: " + rendered);
        }
    }

    private static void run(String name, Runnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable failure) {
            failed++;
            System.out.println("FAIL " + name + ": " + failure.getMessage());
            failure.printStackTrace(System.out);
        }
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    private static void assertTrue(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }

    private static void assertNull(Object value, String label) {
        if (value != null) {
            throw new AssertionError(label + ": expected null but was <" + value + ">");
        }
    }

    private static void assertNotNull(Object value, String label) {
        if (value == null) {
            throw new AssertionError(label + ": expected non-null value");
        }
    }
}