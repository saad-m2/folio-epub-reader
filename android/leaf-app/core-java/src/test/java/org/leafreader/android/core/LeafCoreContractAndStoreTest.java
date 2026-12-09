package org.leafreader.android.core;

import java.util.List;
import java.util.UUID;
import org.leafreader.android.core.bridge.BridgeRequestValidator;
import org.leafreader.android.core.model.AppSettingsRecord;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.model.UriBindingRecord;
import org.leafreader.android.core.store.InMemoryLeafStoreBackend;
import org.leafreader.android.core.store.LeafLibraryService;

public final class LeafCoreContractAndStoreTest {

    private static final String SHA_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String SHA_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String SHA_C = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

    private int passed;
    private int failed;

    public static void main(String[] args) {
        LeafCoreContractAndStoreTest test = new LeafCoreContractAndStoreTest();
        test.runAll();
        System.out.println("LeafCoreContractAndStoreTest: " + test.passed + " passed, " + test.failed + " failed");
        if (test.failed > 0) {
            System.exit(1);
        }
    }

    private void runAll() {
        run("origin accepts https://localhost", this::originAcceptsLocalhost);
        run("origin accepts https://localhost/", this::originAcceptsLocalhostSlash);
        run("origin rejects http://localhost", this::originRejectsHttp);
        run("origin rejects spoofed subdomain", this::originRejectsSpoofedSubdomain);
        run("origin rejects userinfo", this::originRejectsUserinfo);
        run("origin rejects file uri", this::originRejectsFile);
        run("origin rejects null/empty", this::originRejectsNullEmpty);
        run("origin rejects port/path/query/fragment", this::originRejectsPortPathQueryFragment);

        run("uuid validation", this::uuidValidation);
        run("sha256 validation", this::sha256Validation);
        run("mode and pageLayout validation", this::modeAndLayoutValidation);
        run("progress validation", this::progressValidation);
        run("font validation", this::fontValidation);

        run("forbidden key name is case-insensitive", this::forbiddenKeyNameCaseInsensitive);
        run("nested forbidden JSON key rejection", this::nestedForbiddenJsonKeyRejection);
        run("forbidden key scanner allows clean JSON", this::forbiddenKeyScannerAllowsCleanJson);

        run("import duplicate-uri rejection listing and redaction", this::importDuplicateListingAndRedaction);
        run("open save close then stale session rejected", this::openSaveCloseStaleRejected);
        run("stale session rejected after replacement", this::staleAfterReplacement);
        run("stale session rejected after removeBook", this::staleAfterRemoveBook);
        run("stale session rejected after relink", this::staleAfterRelink);
        run("stale session rejected after eraseOnConfirmedDeletion", this::staleAfterErase);

        run("atomic rollback on import commit failure", this::rollbackOnImportFailure);
        run("atomic rollback on replacement commit failure", this::rollbackOnReplacementFailure);
        run("atomic rollback on removal commit failure", this::rollbackOnRemovalFailure);

        run("restored-record recovery preserves progress and locator", this::restoredRecordRecovery);
        run("confirmed deletion then restart then reimport starts fresh", this::confirmedDeletionRestartReimportFresh);
        run("eraseOnConfirmedDeletion then reimport starts fresh", this::eraseOnConfirmedDeletionReimportFresh);
        run("removeBook requires confirmation", this::removeBookRequiresConfirmation);

        run("settings persistence and validation", this::settingsPersistenceAndValidation);
        run("font persistence and validation", this::fontPersistenceAndValidation);
        run("markAvailability preserves record and invalidates sessions", this::markAvailabilityPreservesAndInvalidates);
        run("commitReplacement resets locator/progress when preserved locator is null", this::replacementResetsWhenNoLocator);
        run("saveLocator rejects invalid progress and cross-book session", this::saveLocatorRejectsInvalidInputs);
        run("reconcileRestoredRecords is idempotent", this::reconcileRestoredRecordsIsIdempotent);
        run("title and author reject oversized strings", this::titleAndAuthorRejectOversizedStrings);

        run("getActiveSession returns active session for readable book", this::getActiveSessionReturnsActiveSession);
        run("getActiveSession rejects malformed session id", this::getActiveSessionRejectsMalformedSessionId);
        run("getActiveSession unauthorized after close/remove/permission/replacement/relink flow", this::getActiveSessionUnauthorizedAfterInvalidation);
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

    private void originAcceptsLocalhost() {
        assertTrue(BridgeRequestValidator.isTrustedOrigin("https://localhost"), "exact localhost must be trusted");
    }

    private void originAcceptsLocalhostSlash() {
        assertTrue(BridgeRequestValidator.isTrustedOrigin("https://localhost/"), "localhost slash may be accepted");
    }

    private void originRejectsHttp() {
        assertFalse(BridgeRequestValidator.isTrustedOrigin("http://localhost"), "http must be rejected");
    }

    private void originRejectsSpoofedSubdomain() {
        assertFalse(BridgeRequestValidator.isTrustedOrigin("https://localhost.evil.com"), "spoofed subdomain must be rejected");
    }

    private void originRejectsUserinfo() {
        assertFalse(BridgeRequestValidator.isTrustedOrigin("https://user@localhost"), "userinfo must be rejected");
    }

    private void originRejectsFile() {
        assertFalse(BridgeRequestValidator.isTrustedOrigin("file:///"), "file scheme must be rejected");
    }

    private void originRejectsNullEmpty() {
        assertFalse(BridgeRequestValidator.isTrustedOrigin(null), "null must be rejected");
        assertFalse(BridgeRequestValidator.isTrustedOrigin(""), "empty must be rejected");
    }

    private void originRejectsPortPathQueryFragment() {
        assertFalse(BridgeRequestValidator.isTrustedOrigin("https://localhost:8443"), "port must be rejected");
        assertFalse(BridgeRequestValidator.isTrustedOrigin("https://localhost/app"), "path must be rejected");
        assertFalse(BridgeRequestValidator.isTrustedOrigin("https://localhost?x=1"), "query must be rejected");
        assertFalse(BridgeRequestValidator.isTrustedOrigin("https://localhost/#x"), "fragment must be rejected");
        assertFalse(BridgeRequestValidator.isTrustedOrigin("https://localhost:443"), "explicit port must be rejected");
    }

    private void uuidValidation() {
        String good = UUID.randomUUID().toString();
        assertTrue(BridgeRequestValidator.isValidUuid(good), "random UUID must be valid");
        assertFalse(BridgeRequestValidator.isValidUuid("not-a-uuid"), "bad uuid rejected");
        assertFalse(BridgeRequestValidator.isValidUuid(""), "empty uuid rejected");
        assertFalse(BridgeRequestValidator.isValidUuid(null), "null uuid rejected");
        assertFalse(BridgeRequestValidator.isValidUuid("123e4567-e89b-12d3-a456-42661417400"), "short uuid rejected");
    }

    private void sha256Validation() {
        assertTrue(BridgeRequestValidator.isValidSha256(SHA_A), "lowercase sha accepted");
        assertFalse(BridgeRequestValidator.isValidSha256("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), "uppercase rejected");
        assertFalse(BridgeRequestValidator.isValidSha256("abc"), "short rejected");
        assertFalse(BridgeRequestValidator.isValidSha256(null), "null rejected");
    }

    private void modeAndLayoutValidation() {
        assertTrue(BridgeRequestValidator.validateMode("continuous"), "continuous ok");
        assertTrue(BridgeRequestValidator.validateMode("paginated"), "paginated ok");
        assertFalse(BridgeRequestValidator.validateMode("scroll"), "unknown mode rejected");
        assertTrue(BridgeRequestValidator.validatePageLayout("single"), "single ok");
        assertTrue(BridgeRequestValidator.validatePageLayout("double"), "double ok");
        assertFalse(BridgeRequestValidator.validatePageLayout("triple"), "unknown layout rejected");
    }

    private void progressValidation() {
        assertTrue(BridgeRequestValidator.validateProgress(0.0), "0 ok");
        assertTrue(BridgeRequestValidator.validateProgress(1.0), "1 ok");
        assertTrue(BridgeRequestValidator.validateProgress(0.5), "0.5 ok");
        assertFalse(BridgeRequestValidator.validateProgress(-0.01), "negative rejected");
        assertFalse(BridgeRequestValidator.validateProgress(1.01), ">1 rejected");
        assertFalse(BridgeRequestValidator.validateProgress(Double.NaN), "NaN rejected");
    }

    private void fontValidation() {
        assertTrue(BridgeRequestValidator.isValidFontId("Noto_Serif-1"), "font id ok");
        assertFalse(BridgeRequestValidator.isValidFontId("bad id!"), "bad font id rejected");
        assertTrue(BridgeRequestValidator.isValidFontFamily("Noto Serif 2"), "font family ok");
        assertFalse(BridgeRequestValidator.isValidFontFamily("Noto/Serif"), "bad family rejected");
    }

    private void forbiddenKeyNameCaseInsensitive() {
        assertTrue(BridgeRequestValidator.containsForbiddenKeyName("selectionText"), "selectionText forbidden");
        assertTrue(BridgeRequestValidator.containsForbiddenKeyName("SelectionText"), "SelectionText forbidden");
        assertTrue(BridgeRequestValidator.containsForbiddenKeyName("TRANSLATIONTEXT"), "TRANSLATIONTEXT forbidden");
        assertFalse(BridgeRequestValidator.containsForbiddenKeyName("locator"), "locator allowed");
    }

    private void nestedForbiddenJsonKeyRejection() {
        String nested = "{"
                + "\"ok\":true,"
                + "\"meta\":{\"items\":[1,{\"deep\":{\"selectionText\":\"leak\"}}]}"
                + "}";
        assertTrue(BridgeRequestValidator.containsForbiddenTextKey(nested), "nested selectionText must be rejected");

        String nestedTranslation = "{\"outer\":[{\"TranslationText\":\"leak\"}]}";
        assertTrue(BridgeRequestValidator.containsForbiddenTextKey(nestedTranslation), "nested translationText case-insensitive rejected");

        String arrayRoot = "[{\"safe\":1},{\"inner\":{\"translationtext\":\"x\"}}]";
        assertTrue(BridgeRequestValidator.containsForbiddenTextKey(arrayRoot), "array nested forbidden key rejected");
    }

    private void forbiddenKeyScannerAllowsCleanJson() {
        String clean = "{\"locator\":{\"cfi\":\"/4/2\",\"chapter\":\"One\"},\"progress\":0.25,\"nested\":[{\"ok\":true}]}";
        assertFalse(BridgeRequestValidator.containsForbiddenTextKey(clean), "clean JSON must be allowed");
        assertFalse(BridgeRequestValidator.containsForbiddenTextKey(null), "null treated as no-key");
        assertFalse(BridgeRequestValidator.containsForbiddenTextKey(""), "empty treated as no-key");
    }

    private void importDuplicateListingAndRedaction() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 1000L;

        UriBindingRecord binding = new UriBindingRecord(UUID.randomUUID().toString(),
                "content://com.example.provider/docs/SECRET%20URI?token=abc",
                "com.example.provider", true, now);
        BridgeResult<LibraryBookRecord> imported = service.importBook(
                "Dune", "Frank Herbert", "pkg-1", SHA_A, 1234L, binding, "image/jpeg", "cover-1", now);
        assertTrue(imported.ok(), "import must succeed");
        LibraryBookRecord book = imported.value();
        assertNotNull(book, "book");
        assertEquals(BookAvailability.READABLE, book.availability(), "availability");
        assertEquals(1, book.accessGeneration(), "generation");
        assertEquals(0.0, book.progress(), 0.000001, "fresh progress");

        BridgeResult<LibraryBookRecord> dup = service.importBook(
                "Dune 2", "Other", "pkg-2", SHA_B, 555L,
                new UriBindingRecord(UUID.randomUUID().toString(),
                        "content://com.example.provider/docs/SECRET%20URI?token=abc",
                        "com.example.provider", true, now + 1),
                null, null, now + 1);
        assertFalse(dup.ok(), "duplicate URI must fail");
        assertEquals(SafeErrorCode.INVALID_REQUEST, dup.errorCode(), "duplicate URI error");

        BridgeResult<LibraryBookRecord> imported2 = service.importBook(
                "Other", "Author", null, SHA_B, 2000L,
                new UriBindingRecord(UUID.randomUUID().toString(),
                        "content://com.example.provider/docs/OTHER", "com.example.provider", true, now + 2),
                null, null, now + 2);
        assertTrue(imported2.ok(), "second import must succeed");

        List<LibraryBookRecord> listed = backend.listBooksOrderedByLastOpened();
        assertEquals(2, listed.size(), "list size");
        // neither opened yet; tie-broken by bookId, but both present
        assertNotNull(backend.getBook(book.bookId()), "book present");

        String bookString = book.toString();
        assertFalse(bookString.contains("SECRET%20URI"), "book toString must not leak URI");
        assertFalse(bookString.contains("token=abc"), "book toString must not leak URI token");

        UriBindingRecord storedBinding = backend.getUriBinding(book.bookId());
        assertNotNull(storedBinding, "binding present");
        String bindingString = storedBinding.toString();
        assertFalse(bindingString.contains("SECRET%20URI"), "binding toString must not leak URI");
        assertFalse(bindingString.contains("token=abc"), "binding toString must not leak URI token");
        assertTrue(bindingString.contains("<redacted>"), "binding toString must redact URI");

        // Locator quote redaction check.
        LibraryBookRecord withLocator = new LibraryBookRecord(
                UUID.randomUUID().toString(), "T", "A", null, SHA_C, 10L, 0.1, BookAvailability.READABLE,
                1, "{\"quote\":\"SENSITIVE QUOTE\",\"cfi\":\"/2\"}", null, null, 1L, 0L, 1L);
        String locatorString = withLocator.toString();
        assertFalse(locatorString.contains("SENSITIVE QUOTE"), "toString must not print raw locator quote");
        assertTrue(locatorString.contains("<present>"), "toString should indicate locator presence");
    }

    private void openSaveCloseStaleRejected() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 2000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A,
                "content://provider/docs/1", now);

        BridgeResult<ReaderSession> opened = service.openSession(book.bookId(), now + 1);
        assertTrue(opened.ok(), "open must succeed");
        ReaderSession session = opened.value();
        assertNotNull(session, "session");
        assertEquals(book.bookId(), session.bookId(), "session bookId");
        assertEquals(1, session.accessGeneration(), "session generation");

        BridgeResult<LibraryBookRecord> saved = service.saveLocator(
                session.sessionId(), book.bookId(), "{\"cfi\":\"/4/2[chap01]\"}", 0.42, now + 2);
        assertTrue(saved.ok(), "save must succeed");
        assertEquals(0.42, saved.value().progress(), 0.000001, "saved progress");
        assertEquals("{\"cfi\":\"/4/2[chap01]\"}", saved.value().locatorJson(), "saved locator");

        BridgeResult<Void> closed = service.closeSession(session.sessionId());
        assertTrue(closed.ok(), "close must succeed");

        BridgeResult<LibraryBookRecord> stale = service.saveLocator(
                session.sessionId(), book.bookId(), "{\"cfi\":\"/9\"}", 0.9, now + 3);
        assertFalse(stale.ok(), "stale save must fail");
        assertEquals(SafeErrorCode.UNAUTHORIZED, stale.errorCode(), "stale error");
    }

    private void staleAfterReplacement() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 3000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A,
                "content://provider/docs/r1", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertNotNull(session, "session");

        BridgeResult<LibraryBookRecord> replaced = service.commitReplacement(
                book.bookId(), "New Title", "New Author", "pkg-new", SHA_B, 999L,
                new UriBindingRecord(UUID.randomUUID().toString(),
                        "content://provider/docs/r2", "provider", true, now + 2),
                null, 0.0, now + 2);
        assertTrue(replaced.ok(), "replacement must succeed");
        assertEquals(2, replaced.value().accessGeneration(), "generation incremented");
        assertEquals(0.0, replaced.value().progress(), 0.000001, "progress reset when locator null");
        assertNull(replaced.value().locatorJson(), "locator reset");
        assertEquals(0, service.activeSessionCountForBook(book.bookId()), "sessions invalidated");

        BridgeResult<LibraryBookRecord> stale = service.saveLocator(
                session.sessionId(), book.bookId(), "{\"cfi\":\"/old\"}", 0.7, now + 3);
        assertFalse(stale.ok(), "stale write after replacement must fail");
        assertEquals(SafeErrorCode.UNAUTHORIZED, stale.errorCode(), "stale after replacement error");
    }

    private void staleAfterRemoveBook() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 4000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A,
                "content://provider/docs/d1", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertNotNull(session, "session");

        BridgeResult<Void> removed = service.removeBook(book.bookId(), true);
        assertTrue(removed.ok(), "remove must succeed");
        assertNull(backend.getBook(book.bookId()), "book deleted");
        assertNull(backend.getUriBinding(book.bookId()), "binding deleted");
        assertEquals(0, service.activeSessionCountForBook(book.bookId()), "sessions invalidated");

        BridgeResult<LibraryBookRecord> stale = service.saveLocator(
                session.sessionId(), book.bookId(), "{\"cfi\":\"/old\"}", 0.7, now + 2);
        assertFalse(stale.ok(), "stale write after remove must fail");
        assertEquals(SafeErrorCode.UNAUTHORIZED, stale.errorCode(), "stale after remove error");
    }

    private void staleAfterRelink() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 5000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A,
                "content://provider/docs/l1", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertNotNull(session, "session");
        // Save progress then simulate missing binding.
        assertTrue(service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/keep\"}", 0.33, now + 2).ok(), "save");

        // Force missing binding by transactional removal of binding only.
        LeafLibraryService service2 = service; // same instance
        // Remove binding through backend directly to simulate backup-excluded loss.
        removeBindingOnly(backend, book.bookId());
        BridgeResult<Integer> reconciled = service2.reconcileRestoredRecords(now + 3);
        assertTrue(reconciled.ok(), "reconcile ok");
        assertEquals(Integer.valueOf(1), reconciled.value(), "one reconciled");
        assertEquals(0, service2.activeSessionCountForBook(book.bookId()), "session invalidated by reconcile");

        BridgeResult<LibraryBookRecord> relinked = service2.relinkRestoredBook(
                book.bookId(),
                new UriBindingRecord(UUID.randomUUID().toString(), "content://provider/docs/l2", "provider", true, now + 4),
                SHA_A,
                now + 4);
        assertTrue(relinked.ok(), "relink ok");
        assertEquals(BookAvailability.READABLE, relinked.value().availability(), "readable after relink");

        BridgeResult<LibraryBookRecord> stale = service2.saveLocator(
                session.sessionId(), book.bookId(), "{\"cfi\":\"/stale\"}", 0.9, now + 5);
        assertFalse(stale.ok(), "stale write after relink must fail");
        assertEquals(SafeErrorCode.UNAUTHORIZED, stale.errorCode(), "stale after relink error");
    }

    private void staleAfterErase() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 6000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A,
                "content://provider/docs/e1", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertNotNull(session, "session");

        BridgeResult<Void> erased = service.eraseOnConfirmedDeletion(book.bookId());
        assertTrue(erased.ok(), "erase must succeed");
        assertNull(backend.getBook(book.bookId()), "book gone");
        assertNull(backend.getUriBinding(book.bookId()), "binding gone");
        assertEquals(0, service.activeSessionCountForBook(book.bookId()), "sessions invalidated");

        BridgeResult<LibraryBookRecord> stale = service.saveLocator(
                session.sessionId(), book.bookId(), "{\"cfi\":\"/old\"}", 0.7, now + 2);
        assertFalse(stale.ok(), "stale write after erase must fail");
        assertEquals(SafeErrorCode.UNAUTHORIZED, stale.errorCode(), "stale after erase error");
    }

    private void rollbackOnImportFailure() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 7000L;
        backend.failNextCommit();
        boolean threw = false;
        try {
            service.importBook("T", "A", null, SHA_A, 10L,
                    new UriBindingRecord(UUID.randomUUID().toString(), "content://p/1", "p", true, now),
                    null, null, now);
        } catch (RuntimeException e) {
            threw = true;
        }
        assertTrue(threw, "commit failure must surface");
        assertEquals(0, backend.listBooksOrderedByLastOpened().size(), "no partial book");
        assertNull(backend.getUriBindingByUri("content://p/1"), "no partial binding");
    }

    private void rollbackOnReplacementFailure() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 8000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/r", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertTrue(service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/keep\"}", 0.25, now + 2).ok(), "save");

        backend.failNextCommit();
        boolean threw = false;
        try {
            service.commitReplacement(book.bookId(), "New", "Auth", "pkg2", SHA_B, 50L,
                    new UriBindingRecord(UUID.randomUUID().toString(), "content://p/r2", "p", true, now + 3),
                    "{\"cfi\":\"/new\"}", 0.9, now + 3);
        } catch (RuntimeException e) {
            threw = true;
        }
        assertTrue(threw, "commit failure must surface");
        LibraryBookRecord current = backend.getBook(book.bookId());
        assertNotNull(current, "book still present");
        assertEquals(SHA_A, current.contentSha256(), "sha unchanged");
        assertEquals(1, current.accessGeneration(), "generation unchanged");
        assertEquals(0.25, current.progress(), 0.000001, "progress unchanged");
        assertEquals("{\"cfi\":\"/keep\"}", current.locatorJson(), "locator unchanged");
        UriBindingRecord binding = backend.getUriBinding(book.bookId());
        assertNotNull(binding, "binding still present");
        assertEquals("content://p/r", binding.documentUri(), "binding uri unchanged");
        // Session was NOT invalidated because commit failed before invalidation.
        assertEquals(1, service.activeSessionCountForBook(book.bookId()), "session preserved on rollback");
    }

    private void rollbackOnRemovalFailure() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 9000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/d", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertNotNull(session, "session");

        backend.failNextCommit();
        boolean threw = false;
        try {
            service.removeBook(book.bookId(), true);
        } catch (RuntimeException e) {
            threw = true;
        }
        assertTrue(threw, "commit failure must surface");
        assertNotNull(backend.getBook(book.bookId()), "book preserved");
        assertNotNull(backend.getUriBinding(book.bookId()), "binding preserved");
        assertEquals(1, service.activeSessionCountForBook(book.bookId()), "session preserved on rollback");
    }
    private void restoredRecordRecovery() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 10000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/restore", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertTrue(service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/saved\",\"quote\":\"SENSITIVE QUOTE\"}", 0.61, now + 2).ok(), "save locator");

        // Simulate backup-excluded URI binding loss (book record restored without binding).
        removeBindingOnly(backend, book.bookId());

        BridgeResult<Integer> reconciled = service.reconcileRestoredRecords(now + 3);
        assertTrue(reconciled.ok(), "reconcile ok");
        assertEquals(Integer.valueOf(1), reconciled.value(), "one affected");
        LibraryBookRecord afterReconcile = backend.getBook(book.bookId());
        assertNotNull(afterReconcile, "book still exists");
        assertEquals(BookAvailability.RESTORED_NEEDS_RELINK, afterReconcile.availability(), "marked needs relink");
        assertEquals("Book", afterReconcile.title(), "title preserved");
        assertEquals("Author", afterReconcile.author(), "author preserved");
        assertEquals(0.61, afterReconcile.progress(), 0.000001, "progress preserved");
        assertEquals("{\"cfi\":\"/saved\",\"quote\":\"SENSITIVE QUOTE\"}", afterReconcile.locatorJson(), "locator preserved");
        assertEquals(0, service.activeSessionCountForBook(book.bookId()), "session invalidated by reconcile");

        BridgeResult<ReaderSession> openAfterLoss = service.openSession(book.bookId(), now + 4);
        assertFalse(openAfterLoss.ok(), "open must fail without binding");
        assertEquals(SafeErrorCode.SOURCE_UNREADABLE, openAfterLoss.errorCode(), "source unreadable");

        BridgeResult<LibraryBookRecord> wrongSha = service.relinkRestoredBook(
                book.bookId(),
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/new", "p", true, now + 5),
                SHA_B,
                now + 5);
        assertFalse(wrongSha.ok(), "wrong sha must fail");
        assertEquals(SafeErrorCode.SOURCE_CHANGED, wrongSha.errorCode(), "source changed");

        BridgeResult<LibraryBookRecord> relinked = service.relinkRestoredBook(
                book.bookId(),
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/new", "p", true, now + 6),
                SHA_A,
                now + 6);
        assertTrue(relinked.ok(), "relink must succeed");
        assertEquals(BookAvailability.READABLE, relinked.value().availability(), "readable");
        assertEquals(2, relinked.value().accessGeneration(), "generation incremented");
        assertEquals(0.61, relinked.value().progress(), 0.000001, "progress preserved after relink");
        assertEquals("{\"cfi\":\"/saved\",\"quote\":\"SENSITIVE QUOTE\"}", relinked.value().locatorJson(), "locator preserved after relink");
        assertNotNull(backend.getUriBinding(book.bookId()), "binding restored");
    }

    private void confirmedDeletionRestartReimportFresh() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 11000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/del", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertTrue(service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/p\"}", 0.77, now + 2).ok(), "save");

        assertTrue(service.removeBook(book.bookId(), true).ok(), "remove confirmed");
        assertNull(backend.getBook(book.bookId()), "book removed");
        assertNull(backend.getUriBinding(book.bookId()), "binding removed");

        // Simulate restart: new service instance over same backend.
        LeafLibraryService restarted = new LeafLibraryService(backend);
        BridgeResult<LibraryBookRecord> reimported = restarted.importBook(
                "Book Again", "Author Again", null, SHA_A, 555L,
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/del2", "p", true, now + 3),
                null, null, now + 3);
        assertTrue(reimported.ok(), "reimport ok");
        LibraryBookRecord fresh = reimported.value();
        assertNotNull(fresh, "fresh book");
        assertFalse(fresh.bookId().equals(book.bookId()), "fresh book id");
        assertEquals(0.0, fresh.progress(), 0.000001, "fresh progress");
        assertNull(fresh.locatorJson(), "fresh locator");
        assertEquals(1, fresh.accessGeneration(), "fresh generation");
    }

    private void eraseOnConfirmedDeletionReimportFresh() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 12000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/erase", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertTrue(service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/p\"}", 0.5, now + 2).ok(), "save");

        assertTrue(service.eraseOnConfirmedDeletion(book.bookId()).ok(), "erase ok");
        assertNull(backend.getBook(book.bookId()), "book removed");
        assertNull(backend.getUriBinding(book.bookId()), "binding removed");

        LeafLibraryService restarted = new LeafLibraryService(backend);
        BridgeResult<LibraryBookRecord> reimported = restarted.importBook(
                "Book Again", "Author Again", null, SHA_A, 777L,
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/erase2", "p", true, now + 3),
                null, null, now + 3);
        assertTrue(reimported.ok(), "reimport ok");
        assertEquals(0.0, reimported.value().progress(), 0.000001, "fresh progress");
        assertNull(reimported.value().locatorJson(), "fresh locator");
    }

    private void removeBookRequiresConfirmation() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 13000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/noconfirm", now);

        BridgeResult<Void> notConfirmed = service.removeBook(book.bookId(), false);
        assertFalse(notConfirmed.ok(), "unconfirmed remove must fail");
        assertEquals(SafeErrorCode.INVALID_REQUEST, notConfirmed.errorCode(), "error code");
        assertNotNull(backend.getBook(book.bookId()), "book still present");
        assertNotNull(backend.getUriBinding(book.bookId()), "binding still present");
    }

    private void settingsPersistenceAndValidation() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);

        BridgeResult<AppSettingsRecord> initial = service.getSettings();
        assertTrue(initial.ok(), "get settings ok");
        assertNotNull(initial.value(), "defaults returned before first save");
        assertEquals("continuous", initial.value().mode(), "default mode");
        assertEquals("single", initial.value().pageLayout(), "default pageLayout");
        assertNull(initial.value().appearanceJson(), "default appearanceJson");
        assertEquals(0L, initial.value().updatedAtEpochMs(), "default updatedAtEpochMs");

        BridgeResult<AppSettingsRecord> saved = service.saveSettings("paginated", "double", "{\"theme\":\"sepia\"}", 10L);
        assertTrue(saved.ok(), "save settings ok");
        assertEquals("paginated", saved.value().mode(), "mode");
        assertEquals("double", saved.value().pageLayout(), "layout");
        assertEquals("{\"theme\":\"sepia\"}", saved.value().appearanceJson(), "appearance");

        BridgeResult<AppSettingsRecord> reloaded = service.getSettings();
        assertTrue(reloaded.ok(), "reload ok");
        assertNotNull(reloaded.value(), "present");
        assertEquals("paginated", reloaded.value().mode(), "mode persisted");

        BridgeResult<AppSettingsRecord> badMode = service.saveSettings("sideways", "single", null, 11L);
        assertFalse(badMode.ok(), "bad mode rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, badMode.errorCode(), "bad mode code");

        BridgeResult<AppSettingsRecord> badLayout = service.saveSettings("continuous", "triple", null, 11L);
        assertFalse(badLayout.ok(), "bad layout rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, badLayout.errorCode(), "bad layout code");

        BridgeResult<AppSettingsRecord> forbidden = service.saveSettings("continuous", "single", "{\"selectionText\":\"x\"}", 11L);
        assertFalse(forbidden.ok(), "forbidden appearance key rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, forbidden.errorCode(), "forbidden key code");
    }

    private void fontPersistenceAndValidation() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);

        BridgeResult<FontRecord> reg = service.registerFont("noto_serif-1", "Noto Serif", "bundled", "fonts/noto.ttf", 5L);
        assertTrue(reg.ok(), "register ok");
        assertEquals("noto_serif-1", reg.value().fontId(), "fontId");

        BridgeResult<List<FontRecord>> listed = service.listFonts();
        assertTrue(listed.ok(), "list ok");
        assertEquals(1, listed.value().size(), "one font");

        BridgeResult<FontRecord> badId = service.registerFont("bad id!", "Noto Serif", "bundled", "fonts/noto.ttf", 6L);
        assertFalse(badId.ok(), "bad font id rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, badId.errorCode(), "bad font id code");

        BridgeResult<FontRecord> badFamily = service.registerFont("ok-id", "Bad/Family", "bundled", "fonts/noto.ttf", 6L);
        assertFalse(badFamily.ok(), "bad family rejected");

        BridgeResult<FontRecord> badSource = service.registerFont("ok-id2", "Noto Serif", "remote", "fonts/noto.ttf", 6L);
        assertFalse(badSource.ok(), "bad source rejected");

        BridgeResult<Void> removed = service.removeFont("noto_serif-1");
        assertTrue(removed.ok(), "remove font ok");
        assertEquals(0, service.listFonts().value().size(), "font removed");

        BridgeResult<Void> missing = service.removeFont("noto_serif-1");
        assertFalse(missing.ok(), "remove missing font fails");
        assertEquals(SafeErrorCode.NOT_FOUND, missing.errorCode(), "missing font code");
    }

    private void markAvailabilityPreservesAndInvalidates() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 14000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/avail", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertTrue(service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/p\"}", 0.2, now + 2).ok(), "save");

        BridgeResult<LibraryBookRecord> marked = service.markAvailability(book.bookId(), BookAvailability.PERMISSION_LOST, now + 3);
        assertTrue(marked.ok(), "mark ok");
        assertEquals(BookAvailability.PERMISSION_LOST, marked.value().availability(), "availability");
        assertEquals(0.2, marked.value().progress(), 0.000001, "progress preserved");
        assertEquals("{\"cfi\":\"/p\"}", marked.value().locatorJson(), "locator preserved");
        assertEquals(0, service.activeSessionCountForBook(book.bookId()), "sessions invalidated");

        BridgeResult<LibraryBookRecord> stale = service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/x\"}", 0.9, now + 4);
        assertFalse(stale.ok(), "stale after mark");
        assertEquals(SafeErrorCode.UNAUTHORIZED, stale.errorCode(), "stale code");

        BridgeResult<LibraryBookRecord> bad = service.markAvailability(book.bookId(), BookAvailability.READABLE, now + 5);
        assertFalse(bad.ok(), "cannot mark readable via markAvailability");
        assertEquals(SafeErrorCode.INVALID_REQUEST, bad.errorCode(), "bad mark code");
    }

    private void replacementResetsWhenNoLocator() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 15000L;
        LibraryBookRecord book = importOne(service, "Book", "Author", SHA_A, "content://p/repl2", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertTrue(service.saveLocator(session.sessionId(), book.bookId(), "{\"cfi\":\"/p\"}", 0.8, now + 2).ok(), "save");

        BridgeResult<LibraryBookRecord> replaced = service.commitReplacement(
                book.bookId(), "N", "A2", null, SHA_B, 123L,
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/repl2b", "p", true, now + 3),
                null, 0.8, now + 3);
        assertTrue(replaced.ok(), "replace ok");
        assertEquals(0.0, replaced.value().progress(), 0.000001, "progress reset to 0 when locator null");
        assertNull(replaced.value().locatorJson(), "locator null");
    }

    private void saveLocatorRejectsInvalidInputs() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 16000L;
        LibraryBookRecord bookA = importOne(service, "A", "Author", SHA_A, "content://p/a", now);
        LibraryBookRecord bookB = importOne(service, "B", "Author", SHA_B, "content://p/b", now + 1);
        ReaderSession sessionA = service.openSession(bookA.bookId(), now + 2).value();

        BridgeResult<LibraryBookRecord> badProgress = service.saveLocator(sessionA.sessionId(), bookA.bookId(), "{\"cfi\":\"/x\"}", 1.5, now + 3);
        assertFalse(badProgress.ok(), "progress > 1 rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, badProgress.errorCode(), "code");

        BridgeResult<LibraryBookRecord> nanProgress = service.saveLocator(sessionA.sessionId(), bookA.bookId(), "{\"cfi\":\"/x\"}", Double.NaN, now + 3);
        assertFalse(nanProgress.ok(), "NaN rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, nanProgress.errorCode(), "code");

        BridgeResult<LibraryBookRecord> crossBook = service.saveLocator(sessionA.sessionId(), bookB.bookId(), "{\"cfi\":\"/x\"}", 0.1, now + 3);
        assertFalse(crossBook.ok(), "cross-book session rejected");
        assertEquals(SafeErrorCode.UNAUTHORIZED, crossBook.errorCode(), "cross-book code");

        BridgeResult<LibraryBookRecord> forbidden = service.saveLocator(sessionA.sessionId(), bookA.bookId(), "{\"selectionText\":\"nope\"}", 0.1, now + 3);
        assertFalse(forbidden.ok(), "forbidden locator key rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, forbidden.errorCode(), "forbidden code");
    }

    private void reconcileRestoredRecordsIsIdempotent() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 17000L;
        LibraryBookRecord book = importOne(service, "Restored Book", "Author", SHA_A, "content://p/reconcile", now);
        removeBindingOnly(backend, book.bookId());

        BridgeResult<Integer> firstPass = service.reconcileRestoredRecords(now + 10);
        assertTrue(firstPass.ok(), "first pass ok");
        assertEquals(Integer.valueOf(1), firstPass.value(), "first pass marks restored");
        LibraryBookRecord afterFirst = backend.getBook(book.bookId());
        assertNotNull(afterFirst, "book present after first pass");
        assertEquals(BookAvailability.RESTORED_NEEDS_RELINK, afterFirst.availability(), "restored status");
        assertEquals(now + 10, afterFirst.updatedAtEpochMs(), "timestamp updated on first pass");

        BridgeResult<Integer> secondPass = service.reconcileRestoredRecords(now + 20);
        assertTrue(secondPass.ok(), "second pass ok");
        assertEquals(Integer.valueOf(0), secondPass.value(), "second pass is a no-op");
        LibraryBookRecord afterSecond = backend.getBook(book.bookId());
        assertNotNull(afterSecond, "book present after second pass");
        assertEquals(now + 10, afterSecond.updatedAtEpochMs(), "timestamp unchanged on second pass");
    }

    private void titleAndAuthorRejectOversizedStrings() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        String over500 = "a".repeat(501);
        long now = 18000L;

        BridgeResult<LibraryBookRecord> badTitle = service.importBook(
                over500, "Author", null, SHA_A, 100L,
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/t1", "p", true, now),
                null, null, now);
        assertFalse(badTitle.ok(), "oversized title rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, badTitle.errorCode(), "oversized title code");

        BridgeResult<LibraryBookRecord> badAuthor = service.importBook(
                "Title", over500, null, SHA_A, 100L,
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/t2", "p", true, now),
                null, null, now);
        assertFalse(badAuthor.ok(), "oversized author rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, badAuthor.errorCode(), "oversized author code");
    }

    private void getActiveSessionReturnsActiveSession() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 19000L;
        LibraryBookRecord book = importOne(service, "Active", "Author", SHA_A, "content://p/active", now);
        ReaderSession session = service.openSession(book.bookId(), now + 1).value();
        assertNotNull(session, "session");

        BridgeResult<ReaderSession> active = service.getActiveSession(session.sessionId());
        assertTrue(active.ok(), "active session should resolve");
        assertNotNull(active.value(), "active session value");
        assertEquals(session.sessionId(), active.value().sessionId(), "sessionId");
        assertEquals(session.bookId(), active.value().bookId(), "bookId");
        assertEquals(session.accessGeneration(), active.value().accessGeneration(), "generation");
    }

    private void getActiveSessionRejectsMalformedSessionId() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);

        BridgeResult<ReaderSession> bad = service.getActiveSession("not-a-uuid");
        assertFalse(bad.ok(), "malformed sessionId must fail");
        assertEquals(SafeErrorCode.INVALID_REQUEST, bad.errorCode(), "invalid request");

        BridgeResult<ReaderSession> nil = service.getActiveSession(null);
        assertFalse(nil.ok(), "null sessionId must fail");
        assertEquals(SafeErrorCode.INVALID_REQUEST, nil.errorCode(), "null invalid request");
    }

    private void getActiveSessionUnauthorizedAfterInvalidation() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        long now = 20000L;

        LibraryBookRecord closedBook = importOne(service, "Closed", "Author", SHA_A, "content://p/closed", now);
        ReaderSession closedSession = service.openSession(closedBook.bookId(), now + 1).value();
        assertTrue(service.closeSession(closedSession.sessionId()).ok(), "close ok");
        BridgeResult<ReaderSession> afterClose = service.getActiveSession(closedSession.sessionId());
        assertFalse(afterClose.ok(), "closed session unauthorized");
        assertEquals(SafeErrorCode.UNAUTHORIZED, afterClose.errorCode(), "closed unauthorized");

        LibraryBookRecord removedBook = importOne(service, "Removed", "Author", SHA_B, "content://p/removed", now + 10);
        ReaderSession removedSession = service.openSession(removedBook.bookId(), now + 11).value();
        assertTrue(service.removeBook(removedBook.bookId(), true).ok(), "remove ok");
        BridgeResult<ReaderSession> afterRemove = service.getActiveSession(removedSession.sessionId());
        assertFalse(afterRemove.ok(), "removed session unauthorized");
        assertEquals(SafeErrorCode.UNAUTHORIZED, afterRemove.errorCode(), "removed unauthorized");

        LibraryBookRecord permissionBook = importOne(service, "Permission", "Author", SHA_C, "content://p/permission", now + 20);
        ReaderSession permissionSession = service.openSession(permissionBook.bookId(), now + 21).value();
        assertTrue(service.markAvailability(permissionBook.bookId(), BookAvailability.PERMISSION_LOST, now + 22).ok(), "mark permission lost");
        BridgeResult<ReaderSession> afterPermission = service.getActiveSession(permissionSession.sessionId());
        assertFalse(afterPermission.ok(), "permission-lost session unauthorized");
        assertEquals(SafeErrorCode.UNAUTHORIZED, afterPermission.errorCode(), "permission unauthorized");

        LibraryBookRecord replacementBook = importOne(service, "Replace", "Author", SHA_A, "content://p/replace-a", now + 30);
        ReaderSession replacementSession = service.openSession(replacementBook.bookId(), now + 31).value();
        assertTrue(service.commitReplacement(
                replacementBook.bookId(),
                "Replace New",
                "Author",
                null,
                SHA_B,
                456L,
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/replace-b", "provider", true, now + 32),
                null,
                0.0,
                now + 32).ok(), "replacement ok");
        BridgeResult<ReaderSession> afterReplacement = service.getActiveSession(replacementSession.sessionId());
        assertFalse(afterReplacement.ok(), "replaced session unauthorized");
        assertEquals(SafeErrorCode.UNAUTHORIZED, afterReplacement.errorCode(), "replacement unauthorized");

        LibraryBookRecord relinkBook = importOne(service, "Relink", "Author", SHA_C, "content://p/relink-a", now + 40);
        ReaderSession relinkSession = service.openSession(relinkBook.bookId(), now + 41).value();
        assertTrue(service.saveLocator(relinkSession.sessionId(), relinkBook.bookId(), "{\"cfi\":\"/4\"}", 0.1, now + 42).ok(), "save locator");
        removeBindingOnly(backend, relinkBook.bookId());
        assertTrue(service.reconcileRestoredRecords(now + 43).ok(), "reconcile ok");
        BridgeResult<ReaderSession> afterReconcile = service.getActiveSession(relinkSession.sessionId());
        assertFalse(afterReconcile.ok(), "reconciled session unauthorized");
        assertEquals(SafeErrorCode.UNAUTHORIZED, afterReconcile.errorCode(), "reconcile unauthorized");
        BridgeResult<LibraryBookRecord> relinked = service.relinkRestoredBook(
                relinkBook.bookId(),
                new UriBindingRecord(UUID.randomUUID().toString(), "content://p/relink-b", "provider", true, now + 44),
                SHA_C,
                now + 44);
        assertTrue(relinked.ok(), "relink ok");
        BridgeResult<ReaderSession> afterRelink = service.getActiveSession(relinkSession.sessionId());
        assertFalse(afterRelink.ok(), "post-relink stale session unauthorized");
        assertEquals(SafeErrorCode.UNAUTHORIZED, afterRelink.errorCode(), "relink unauthorized");
    }

    private static LibraryBookRecord importOne(
            LeafLibraryService service,
            String title,
            String author,
            String sha,
            String uri,
            long nowMs) {
        BridgeResult<LibraryBookRecord> result = service.importBook(
                title,
                author,
                null,
                sha,
                100L,
                new UriBindingRecord(UUID.randomUUID().toString(), uri, "provider", true, nowMs),
                null,
                null,
                nowMs);
        if (!result.ok() || result.value() == null) {
            throw new AssertionError("import failed: " + result.errorCode());
        }
        return result.value();
    }

    private static void removeBindingOnly(InMemoryLeafStoreBackend backend, String bookId) {
        // Use a transaction to remove only the URI binding (simulating backup-excluded loss).
        org.leafreader.android.core.store.LeafStoreBackend.Transaction tx = backend.beginTransaction();
        tx.removeUriBinding(bookId);
        tx.commit();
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

    private static void assertNull(Object actual, String message) {
        if (actual != null) {
            throw new AssertionError(message + ": expected null but was " + actual);
        }
    }

    private static void assertNotNull(Object actual, String message) {
        if (actual == null) {
            throw new AssertionError(message + ": expected non-null");
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}