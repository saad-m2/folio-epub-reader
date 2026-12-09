package org.leafreader.android.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.leafreader.android.core.epub.EpubValidationResult;
import org.leafreader.android.core.epub.ValidatedEpub;
import org.leafreader.android.core.importflow.CoverPersistCallback;
import org.leafreader.android.core.importflow.ImportCoordinator;
import org.leafreader.android.core.importflow.ImportEntryPoint;
import org.leafreader.android.core.importflow.ImportEvaluationOutcome;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.model.UriBindingRecord;
import org.leafreader.android.core.revalidation.PreOpenOutcome;
import org.leafreader.android.core.revalidation.RevalidationSummary;
import org.leafreader.android.core.revalidation.SourceAccessClassifier;
import org.leafreader.android.core.revalidation.SourceProbeAdapter;
import org.leafreader.android.core.revalidation.SourceProbeSignal;
import org.leafreader.android.core.revalidation.SourceRevalidationCoordinator;
import org.leafreader.android.core.revalidation.ValidatedEpubSupplier;
import org.leafreader.android.core.store.InMemoryLeafStoreBackend;
import org.leafreader.android.core.store.LeafLibraryService;
import org.leafreader.android.core.store.LeafStoreBackend;

public final class SourceRevalidationAndErasureTest {

    private static final String SHA_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_C = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

    private int passed;
    private int failed;

    public static void main(String[] args) {
        SourceRevalidationAndErasureTest test = new SourceRevalidationAndErasureTest();
        test.runAll();
        System.out.println("SourceRevalidationAndErasureTest: " + test.passed + " passed, " + test.failed + " failed");
        if (test.failed > 0) {
            System.exit(1);
        }
    }

    private void runAll() {
        run("default classifier never erases on positive deletion confirmation", this::defaultClassifierNeverErasesOnPositiveDeletion);
        run("default classifier keeps record for permission revoked, temp unavailable, missing binding", this::defaultClassifierRetainsForOtherSignals);
        run("trusted controlled provider positive deletion erases atomically while reading", this::trustedControlledDeletionErasesWhileReading);
        run("trusted controlled provider without grant does not erase", this::trustedProviderWithoutGrantDoesNotErase);
        run("pre-open matching SHA opens and restores temp unavailable", this::preOpenMatchingShaOpensAndRestores);
        run("pre-open changed SHA preserves record and routes to replacement confirmation", this::preOpenChangedShaRoutesToReplacement);
        run("pre-open changed-to-corrupt/DRM preserves record and returns error", this::preOpenChangedToInvalidPreservesRecord);
        run("stale-generation guard prevents stale revalidation overwrite", this::staleGenerationGuardPreventsOverwrite);
        run("relink matching SHA restores readable and preserves progress/locator", this::relinkMatchingShaRestoresAndPreserves);
        run("relink mismatched SHA queues replacement confirmation without overwriting", this::relinkMismatchedShaQueuesReplacement);
        run("relink requires persistent grant", this::relinkRequiresPersistentGrant);
        run("temporary unavailability recovers automatically on revalidation", this::temporaryUnavailableRecoversOnRevalidation);
        run("missing binding is classified to restored needs relink and preserved", this::missingBindingPreservedAsNeedsRelink);
    }

    private void run(String name, ThrowingRunnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS: " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL: " + name);
            t.printStackTrace(System.out);
        }
    }

    private void defaultClassifierNeverErasesOnPositiveDeletion() {
        SourceAccessClassifier classifier = new SourceAccessClassifier();
        SourceProbeSignal positive = new SourceProbeSignal(
                SourceProbeSignal.ProbeState.POSITIVE_DELETION_CONFIRMED,
                "com.android.providers.downloads.documents",
                null,
                false,
                true);
        assertEquals(SourceAccessClassifier.Action.MARK_TEMPORARILY_UNAVAILABLE, classifier.classify(positive).action(), "default must not erase");

        SourceProbeSignal positiveNoGrant = new SourceProbeSignal(
                SourceProbeSignal.ProbeState.POSITIVE_DELETION_CONFIRMED,
                "com.google.android.apps.docs.storage",
                null,
                false,
                false);
        assertEquals(SourceAccessClassifier.Action.MARK_PERMISSION_LOST, classifier.classify(positiveNoGrant).action(), "no-grant positive deletion must downgrade to permission lost");
    }

    private void defaultClassifierRetainsForOtherSignals() {
        SourceAccessClassifier classifier = new SourceAccessClassifier();
        assertEquals(SourceAccessClassifier.Action.MARK_PERMISSION_LOST,
                classifier.classify(new SourceProbeSignal(SourceProbeSignal.ProbeState.PERMISSION_REVOKED, "com.example.provider", null, false, false)).action(),
                "permission revoked");
        assertEquals(SourceAccessClassifier.Action.MARK_TEMPORARILY_UNAVAILABLE,
                classifier.classify(new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, "com.example.provider", null, true, true)).action(),
                "temporary unavailable");
        assertEquals(SourceAccessClassifier.Action.MARK_RESTORED_NEEDS_RELINK,
                classifier.classify(new SourceProbeSignal(SourceProbeSignal.ProbeState.MISSING_BINDING, "unknown", null, false, false)).action(),
                "missing binding");
    }

    private void trustedControlledDeletionErasesWhileReading() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://trusted.provider/docs/1", "org.leaf.test.trusted", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.42, "{\"href\":\"chapter-1.xhtml\",\"cfi\":\"/4/2\"}");

        BridgeResult<ReaderSession> open = fx.service.openSession(book.bookId(), 2000L);
        assertTrue(open.ok(), "session opens");
        String sessionId = open.value().sessionId();

        SourceAccessClassifier classifier = SourceAccessClassifier.forControlledTestAuthorities(
                new HashSet<String>(Arrays.asList("org.leaf.test.trusted")));
        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, classifier);

        FakeProbeAdapter prober = new FakeProbeAdapter();
        prober.setAvailability(book.bookId(), new SourceProbeSignal(
                SourceProbeSignal.ProbeState.POSITIVE_DELETION_CONFIRMED,
                "org.leaf.test.trusted",
                null,
                false,
                true));

        RevalidationSummary summary = coordinator.revalidateAll(prober, fx.coverStore, 3000L);
        assertEquals(1, summary.checkedCount(), "checked");
        assertEquals(1, summary.erasedCount(), "erased");
        assertEquals(0, summary.books().size(), "book removed from list");
        assertNull(fx.store.getBook(book.bookId()), "db row erased");
        assertNull(fx.store.getUriBinding(book.bookId()), "binding erased");
        assertFalse(fx.service.hasActiveSession(sessionId), "session invalidated");

        BridgeResult<LibraryBookRecord> lateSave = fx.service.saveLocator(
                sessionId, book.bookId(), "{\"href\":\"chapter-2.xhtml\"}", 0.9, 4000L);
        assertFalse(lateSave.ok(), "late save rejected");
        assertEquals(SafeErrorCode.UNAUTHORIZED, lateSave.errorCode(), "late save unauthorized");

        assertTrue(fx.coverStore.deletedBookIds.contains(book.bookId()), "cover deleted after commit");

        // Re-import identical bytes creates a fresh 0% / null locator entry.
        ImportEvaluationOutcome reimport = fx.importCoordinator.evaluateValidatedImport(
                new ValidatedEpub("Book One", "Author", "pkg-1", SHA_A, 100L, null, null),
                "content://trusted.provider/docs/2",
                "org.leaf.test.trusted",
                true,
                ImportEntryPoint.PICKER,
                5000L,
                fx.coverStore);
        assertEquals(ImportEvaluationOutcome.Status.IMPORTED, reimport.status(), "reimported");
        assertNotNull(reimport.book(), "reimported book");
        assertEquals(0.0, reimport.book().progress(), 0.000001, "fresh progress");
        assertNull(reimport.book().locatorJson(), "fresh locator");
        assertFalse(reimport.book().bookId().equals(book.bookId()), "new book id");
    }

    private void trustedProviderWithoutGrantDoesNotErase() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://trusted.provider/docs/1", "org.leaf.test.trusted", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.33, "{\"href\":\"c1.xhtml\"}");

        SourceAccessClassifier classifier = SourceAccessClassifier.forControlledTestAuthorities(
                new HashSet<String>(Arrays.asList("org.leaf.test.trusted")));
        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, classifier);
        FakeProbeAdapter prober = new FakeProbeAdapter();
        prober.setAvailability(book.bookId(), new SourceProbeSignal(
                SourceProbeSignal.ProbeState.POSITIVE_DELETION_CONFIRMED,
                "org.leaf.test.trusted",
                null,
                false,
                false));

        RevalidationSummary summary = coordinator.revalidateAll(prober, fx.coverStore, 2000L);
        assertEquals(0, summary.erasedCount(), "must not erase");
        LibraryBookRecord after = fx.store.getBook(book.bookId());
        assertNotNull(after, "record retained");
        assertEquals(BookAvailability.PERMISSION_LOST, after.availability(), "downgraded to permission lost");
        assertEquals(0.33, after.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"c1.xhtml\"}", after.locatorJson(), "locator preserved");
        assertNotNull(fx.store.getUriBinding(book.bookId()), "binding preserved");
        assertFalse(fx.coverStore.deletedBookIds.contains(book.bookId()), "cover not deleted");
    }

    private void preOpenMatchingShaOpensAndRestores() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.5, "{\"href\":\"ch2.xhtml\",\"cfi\":\"/6/2\"}");
        BridgeResult<LibraryBookRecord> marked = fx.service.markAvailability(book.bookId(), BookAvailability.TEMPORARILY_UNAVAILABLE, 1500L);
        assertTrue(marked.ok(), "marked unavailable");

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        FakeProbeAdapter prober = new FakeProbeAdapter();
        prober.setOpenProbe(book.bookId(), new SourceProbeSignal(
                SourceProbeSignal.ProbeState.READABLE,
                "com.example.provider",
                SHA_A,
                false,
                true));

        PreOpenOutcome outcome = coordinator.prepareOpenBook(
                book.bookId(),
                prober,
                new FixedValidationSupplier(EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "should not validate")),
                2000L);
        assertEquals(PreOpenOutcome.Status.OPENED, outcome.status(), "opened");
        assertNotNull(outcome.session(), "session");
        assertNotNull(outcome.book(), "book");
        assertEquals(BookAvailability.READABLE, outcome.book().availability(), "restored readable");
        assertEquals(0.5, outcome.book().progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"ch2.xhtml\",\"cfi\":\"/6/2\"}", outcome.book().locatorJson(), "locator preserved");
    }

    private void preOpenChangedShaRoutesToReplacement() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.7, "{\"href\":\"ch3.xhtml\"}");
        BridgeResult<ReaderSession> session = fx.service.openSession(book.bookId(), 1500L);
        assertTrue(session.ok(), "session open");

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        FakeProbeAdapter prober = new FakeProbeAdapter();
        prober.setOpenProbe(book.bookId(), new SourceProbeSignal(
                SourceProbeSignal.ProbeState.READABLE,
                "com.example.provider",
                SHA_B,
                false,
                true));
        ValidatedEpub changed = new ValidatedEpub("Book One v2", "Author", "pkg-1", SHA_B, 222L, null, null);

        PreOpenOutcome outcome = coordinator.prepareOpenBook(
                book.bookId(),
                prober,
                new FixedValidationSupplier(EpubValidationResult.success(changed)),
                2000L);
        assertEquals(PreOpenOutcome.Status.SOURCE_CHANGED, outcome.status(), "source changed");
        assertNotNull(outcome.conflictOutcome(), "conflict outcome");
        assertEquals(ImportEvaluationOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, outcome.conflictOutcome().status(), "replacement confirmation");
        assertFalse(outcome.conflictOutcome().canAddSeparately(), "cannot add separately");
        assertEquals("This EPUB file changed since it was added. Review replacement to keep reading.", outcome.message(), "message");

        LibraryBookRecord preserved = fx.store.getBook(book.bookId());
        assertNotNull(preserved, "book preserved");
        assertEquals(SHA_A, preserved.contentSha256(), "sha preserved");
        assertEquals(0.7, preserved.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"ch3.xhtml\"}", preserved.locatorJson(), "locator preserved");
        assertFalse(fx.service.hasActiveSession(session.value().sessionId()), "session invalidated");
    }

    private void preOpenChangedToInvalidPreservesRecord() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.25, "{\"href\":\"ch1.xhtml\"}");

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        FakeProbeAdapter prober = new FakeProbeAdapter();
        prober.setOpenProbe(book.bookId(), new SourceProbeSignal(
                SourceProbeSignal.ProbeState.READABLE,
                "com.example.provider",
                SHA_B,
                false,
                true));

        PreOpenOutcome outcome = coordinator.prepareOpenBook(
                book.bookId(),
                prober,
                new FixedValidationSupplier(EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The selected file is not a valid EPUB.")),
                2000L);
        assertEquals(PreOpenOutcome.Status.SOURCE_CHANGED, outcome.status(), "source changed status");
        assertNotNull(outcome.conflictOutcome(), "conflict outcome present");
        assertEquals(ImportEvaluationOutcome.Status.ERROR, outcome.conflictOutcome().status(), "validation error surfaced");
        assertEquals(SafeErrorCode.INVALID_EPUB, outcome.conflictOutcome().errorCode(), "invalid epub code");

        LibraryBookRecord preserved = fx.store.getBook(book.bookId());
        assertNotNull(preserved, "book preserved");
        assertEquals(SHA_A, preserved.contentSha256(), "original sha preserved");
        assertEquals(0.25, preserved.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"ch1.xhtml\"}", preserved.locatorJson(), "locator preserved");
    }

    private void staleGenerationGuardPreventsOverwrite() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.6, "{\"href\":\"keep.xhtml\"}");

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());

        // Probe bumps generation while the revalidation pass is in flight (simulates concurrent relink/replacement).
        BumpingDuringProbeAdapter staleProber = new BumpingDuringProbeAdapter(fx, book.bookId());
        RevalidationSummary summary = coordinator.revalidateAll(staleProber, fx.coverStore, 2000L);
        assertEquals(1, summary.checkedCount(), "checked");

        LibraryBookRecord after = fx.store.getBook(book.bookId());
        assertNotNull(after, "book still exists");
        assertTrue(after.accessGeneration() > book.accessGeneration(), "generation bumped by concurrent change");
        assertEquals(BookAvailability.READABLE, after.availability(), "availability not overwritten by stale probe");
        assertEquals(0.6, after.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"keep.xhtml\"}", after.locatorJson(), "locator preserved");
        assertEquals(0, summary.erasedCount(), "not erased");
    }

    private void relinkMatchingShaRestoresAndPreserves() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.8, "{\"href\":\"saved.xhtml\"}");
        assertTrue(fx.service.markAvailability(book.bookId(), BookAvailability.PERMISSION_LOST, 1500L).ok(), "marked permission lost");

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        ValidatedEpub picked = new ValidatedEpub("Book One", "Author", "pkg-1", SHA_A, 100L, null, null);
        ImportEvaluationOutcome outcome = coordinator.relinkExistingBook(
                book.bookId(),
                picked,
                "content://provider/docs/new",
                "com.example.provider",
                true,
                fx.coverStore,
                2000L);

        assertEquals(ImportEvaluationOutcome.Status.DUPLICATE_PRESERVED, outcome.status(), "duplicate preserved outcome");
        assertFalse(outcome.shouldOpenReader(), "no auto-open");
        assertEquals("File access restored. Your reading place was preserved.", outcome.message(), "message");
        LibraryBookRecord after = fx.store.getBook(book.bookId());
        assertNotNull(after, "book retained");
        assertEquals(BookAvailability.READABLE, after.availability(), "readable");
        assertEquals(0.8, after.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"saved.xhtml\"}", after.locatorJson(), "locator preserved");
    }

    private void relinkMismatchedShaQueuesReplacement() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.2, "{\"href\":\"old.xhtml\"}");
        assertTrue(fx.service.markAvailability(book.bookId(), BookAvailability.RESTORED_NEEDS_RELINK, 1500L).ok(), "marked needs relink");

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        ValidatedEpub picked = new ValidatedEpub("Book One changed", "Author", "pkg-1", SHA_B, 100L, null, null);
        ImportEvaluationOutcome outcome = coordinator.relinkExistingBook(
                book.bookId(),
                picked,
                "content://provider/docs/new",
                "com.example.provider",
                true,
                fx.coverStore,
                2000L);

        assertEquals(ImportEvaluationOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, outcome.status(), "replacement confirmation");
        assertFalse(outcome.canAddSeparately(), "cannot add separately");
        LibraryBookRecord after = fx.store.getBook(book.bookId());
        assertNotNull(after, "book preserved");
        assertEquals(SHA_A, after.contentSha256(), "sha not overwritten");
        assertEquals(0.2, after.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"old.xhtml\"}", after.locatorJson(), "locator preserved");
    }

    private void relinkRequiresPersistentGrant() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        ValidatedEpub picked = new ValidatedEpub("Book One", "Author", "pkg-1", SHA_A, 100L, null, null);
        ImportEvaluationOutcome outcome = coordinator.relinkExistingBook(
                book.bookId(),
                picked,
                "content://provider/docs/new",
                "com.example.provider",
                false,
                fx.coverStore,
                2000L);
        assertEquals(ImportEvaluationOutcome.Status.ERROR, outcome.status(), "error");
        assertEquals(SafeErrorCode.SOURCE_UNREADABLE, outcome.errorCode(), "source unreadable");
    }

    private void temporaryUnavailableRecoversOnRevalidation() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.55, "{\"href\":\"chap.xhtml\"}");
        assertTrue(fx.service.markAvailability(book.bookId(), BookAvailability.TEMPORARILY_UNAVAILABLE, 1500L).ok(), "temp unavailable");

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        FakeProbeAdapter prober = new FakeProbeAdapter();
        prober.setAvailability(book.bookId(), new SourceProbeSignal(
                SourceProbeSignal.ProbeState.READABLE,
                "com.example.provider",
                null,
                false,
                true));

        RevalidationSummary summary = coordinator.revalidateAll(prober, fx.coverStore, 2000L);
        assertEquals(1, summary.checkedCount(), "checked");
        assertEquals(1, summary.updatedCount(), "updated");
        LibraryBookRecord after = fx.store.getBook(book.bookId());
        assertNotNull(after, "book exists");
        assertEquals(BookAvailability.READABLE, after.availability(), "restored readable");
        assertEquals(0.55, after.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"chap.xhtml\"}", after.locatorJson(), "locator preserved");
    }

    private void missingBindingPreservedAsNeedsRelink() {
        Fixture fx = newFixture();
        LibraryBookRecord book = fx.importBook(SHA_A, "content://provider/docs/1", "com.example.provider", "Book One");
        fx.openAndSaveProgress(book.bookId(), 0.15, "{\"href\":\"p.xhtml\"}");
        // Remove binding to simulate restored backup without device-local binding.
        LeafStoreBackend.Transaction tx = fx.store.beginTransaction();
        tx.removeUriBinding(book.bookId());
        tx.commit();

        SourceRevalidationCoordinator coordinator = new SourceRevalidationCoordinator(
                fx.service, fx.store, fx.importCoordinator, new SourceAccessClassifier());
        FakeProbeAdapter prober = new FakeProbeAdapter();
        RevalidationSummary summary = coordinator.revalidateAll(prober, fx.coverStore, 2000L);
        assertEquals(1, summary.checkedCount(), "checked");
        assertEquals(1, summary.updatedCount(), "updated");

        LibraryBookRecord after = fx.store.getBook(book.bookId());
        assertNotNull(after, "book retained");
        assertEquals(BookAvailability.RESTORED_NEEDS_RELINK, after.availability(), "needs relink");
        assertEquals(0.15, after.progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"p.xhtml\"}", after.locatorJson(), "locator preserved");
    }

    // ---- helpers ----

    private static Fixture newFixture() {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        ImportCoordinator importCoordinator = new ImportCoordinator(service, store);
        RecordingCoverStore coverStore = new RecordingCoverStore();
        return new Fixture(store, service, importCoordinator, coverStore);
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertFalse(boolean condition, String message) {
        if (condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertEquals(double expected, double actual, double delta, String message) {
        if (Math.abs(expected - actual) > delta) {
            throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertNotNull(Object value, String message) {
        if (value == null) {
            throw new AssertionError(message + " was null");
        }
    }

    private static void assertNull(Object value, String message) {
        if (value != null) {
            throw new AssertionError(message + " expected null but was " + value);
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class Fixture {
        final InMemoryLeafStoreBackend store;
        final LeafLibraryService service;
        final ImportCoordinator importCoordinator;
        final RecordingCoverStore coverStore;

        Fixture(InMemoryLeafStoreBackend store, LeafLibraryService service, ImportCoordinator importCoordinator, RecordingCoverStore coverStore) {
            this.store = store;
            this.service = service;
            this.importCoordinator = importCoordinator;
            this.coverStore = coverStore;
        }

        LibraryBookRecord importBook(String sha, String uri, String authority, String title) {
            long now = 1000L;
            BridgeResult<LibraryBookRecord> result = service.importBook(
                    title,
                    "Author",
                    "pkg-1",
                    sha,
                    100L,
                    new UriBindingRecord(UUID.randomUUID().toString(), uri, authority, true, now),
                    "image/png",
                    "cover-" + sha.substring(0, 8),
                    now);
            if (!result.ok() || result.value() == null) {
                throw new AssertionError("import failed: " + result.errorCode());
            }
            return result.value();
        }

        void openAndSaveProgress(String bookId, double progress, String locatorJson) {
            BridgeResult<ReaderSession> opened = service.openSession(bookId, 1200L);
            if (!opened.ok() || opened.value() == null) {
                throw new AssertionError("open failed: " + opened.errorCode());
            }
            BridgeResult<LibraryBookRecord> saved = service.saveLocator(
                    opened.value().sessionId(), bookId, locatorJson, progress, 1300L);
            if (!saved.ok()) {
                throw new AssertionError("save failed: " + saved.errorCode());
            }
            BridgeResult<Void> closed = service.closeSession(opened.value().sessionId());
            if (!closed.ok()) {
                throw new AssertionError("close failed: " + closed.errorCode());
            }
        }
    }

    private static final class FakeProbeAdapter implements SourceProbeAdapter {
        private final Map<String, SourceProbeSignal> availability = new HashMap<String, SourceProbeSignal>();
        private final Map<String, SourceProbeSignal> open = new HashMap<String, SourceProbeSignal>();

        void setAvailability(String bookId, SourceProbeSignal signal) {
            availability.put(bookId, signal);
        }

        void setOpenProbe(String bookId, SourceProbeSignal signal) {
            open.put(bookId, signal);
        }

        @Override
        public SourceProbeSignal probeAvailability(LibraryBookRecord book, UriBindingRecord binding) {
            SourceProbeSignal signal = availability.get(book.bookId());
            if (signal == null) {
                signal = new SourceProbeSignal(SourceProbeSignal.ProbeState.READABLE, binding.providerAuthority(), null, false, true);
            }
            return signal;
        }

        @Override
        public SourceProbeSignal probeForOpen(LibraryBookRecord book, UriBindingRecord binding) {
            SourceProbeSignal signal = open.get(book.bookId());
            if (signal == null) {
                signal = probeAvailability(book, binding);
            }
            return signal;
        }
    }

    private static final class BumpingDuringProbeAdapter implements SourceProbeAdapter {
        private final Fixture fx;
        private final String bookId;

        BumpingDuringProbeAdapter(Fixture fx, String bookId) {
            this.fx = fx;
            this.bookId = bookId;
        }

        @Override
        public SourceProbeSignal probeAvailability(LibraryBookRecord book, UriBindingRecord binding) {
            if (book.bookId().equals(bookId)) {
                // Simulate relink/replacement completing while probe was in flight.
                BridgeResult<LibraryBookRecord> relinked = fx.service.relinkRestoredBook(
                        book.bookId(),
                        new UriBindingRecord(book.bookId(), "content://provider/docs/relinked", binding.providerAuthority(), true, 1500L),
                        book.contentSha256(),
                        1500L);
                if (!relinked.ok()) {
                    throw new AssertionError("relink failed: " + relinked.errorCode());
                }
            }
            return new SourceProbeSignal(SourceProbeSignal.ProbeState.TEMPORARILY_UNAVAILABLE, binding.providerAuthority(), null, true, true);
        }

        @Override
        public SourceProbeSignal probeForOpen(LibraryBookRecord book, UriBindingRecord binding) {
            return probeAvailability(book, binding);
        }
    }

    private static final class FixedValidationSupplier implements ValidatedEpubSupplier {
        private final EpubValidationResult result;

        FixedValidationSupplier(EpubValidationResult result) {
            this.result = result;
        }

        @Override
        public EpubValidationResult validateChangedSource(LibraryBookRecord book, UriBindingRecord binding) {
            return result;
        }
    }

    private static final class RecordingCoverStore implements CoverPersistCallback {
        final List<String> deletedBookIds = new ArrayList<String>();
        final Map<String, byte[]> coversByKey = new HashMap<String, byte[]>();

        @Override
        public String saveCover(String bookId, String mime, byte[] bytes) throws IOException {
            String key = bookId + ".bin";
            coversByKey.put(key, Arrays.copyOf(bytes, bytes.length));
            return key;
        }

        @Override
        public void deleteCover(String bookId, String coverKey) throws IOException {
            deletedBookIds.add(bookId);
            coversByKey.remove(coverKey);
        }
    }
}
