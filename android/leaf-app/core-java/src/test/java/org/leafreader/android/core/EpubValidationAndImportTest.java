package org.leafreader.android.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.leafreader.android.core.epub.BoundedInputSupplier;
import org.leafreader.android.core.epub.EpubBudgetLimits;
import org.leafreader.android.core.epub.EpubValidationResult;
import org.leafreader.android.core.epub.GuardedEpubValidator;
import org.leafreader.android.core.epub.HeaderImageBoundsProber;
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
import org.leafreader.android.core.store.InMemoryLeafStoreBackend;
import org.leafreader.android.core.store.LeafLibraryService;

public final class EpubValidationAndImportTest {

    private int passed;
    private int failed;

    public static void main(String[] args) throws Exception {
        EpubValidationAndImportTest test = new EpubValidationAndImportTest();
        test.runAll();
        System.out.println("EpubValidationAndImportTest: " + test.passed + " passed, " + test.failed + " failed");
        if (test.failed > 0) {
            System.exit(1);
        }
    }

    private void runAll() throws Exception {
        run("valid EPUB 3 with PNG cover", this::validEpub3PngCover);
        run("valid EPUB 2 with JPEG cover", this::validEpub2JpegCover);
        run("reject DRM encryption.xml", this::rejectDrm);
        run("reject fixed-layout pre-paginated", this::rejectFixedLayout);
        run("reject scripted manifest item", this::rejectScripted);
        run("reject SMIL/media-overlay", this::rejectSmilAndMediaOverlay);
        run("reject DOCTYPE/ENTITY in container and opf", this::rejectDoctypeEntity);
        run("reject corrupt/truncated zip and missing container", this::rejectCorruptAndMissingContainer);
        run("reject path traversal entry", this::rejectPathTraversal);
        run("reject budget caps and oversized cover", this::rejectBudgetCaps);
        run("identical sha reimport preserves progress/locator", this::duplicatePreservesProgress);
        run("same URI changed bytes replacement flow", this::sameUriChangedBytesReplacement);
        run("distinct URI same packageIdHint conflict choices", this::packageConflictChoices);
        run("temporary grant flows for OPEN_WITH and SHARE_TO_LEAF", this::temporaryGrantFlows);
        run("manual removal leaves original file bytes untouched", this::manualRemovalLeavesOriginalBytes);
        run("temporary grant cannot commit conflicts or unreadable duplicate", this::temporaryGrantCannotCommitConflictsOrUnreadableDuplicate);
        run("failed replacement preserves original cover", this::failedReplacementPreservesOriginalCover);
        run("pending token cancel and bounded TTL/capacity eviction", this::pendingTokenCancelAndBoundedEviction);
        run("reject item media-overlay attribute without smil mime", this::rejectMediaOverlayAttributeWithoutSmilMime);
    }

    private void run(String name, ThrowingRunnable r) {
        try {
            r.run();
            passed++;
            System.out.println("PASS: " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL: " + name);
            t.printStackTrace(System.out);
        }
    }

    private void validEpub3PngCover() throws Exception {
        byte[] png = makePng(120, 80);
        byte[] epub = buildEpub3("The Wind-Up Bird Chronicle", "Haruki Murakami", "urn:uuid:book-1", "cover.png", "image/png", png, false, false, false, false);
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        EpubValidationResult result = validator.validate(supplier(epub));
        assertTrue(result.ok(), "valid epub 3 should pass");
        ValidatedEpub value = result.value();
        assertEquals("The Wind-Up Bird Chronicle", value.title(), "title");
        assertEquals("Haruki Murakami", value.author(), "author");
        assertEquals("urn:uuid:book-1", value.packageIdHint(), "packageIdHint");
        assertEquals(sha256Hex(epub), value.sha256(), "sha256");
        assertEquals((long) epub.length, value.byteLength(), "byteLength");
        assertEquals("image/png", value.coverMime(), "cover mime");
        assertNotNull(value.coverBytes(), "cover bytes");
        assertTrue(Arrays.equals(png, value.coverBytes()), "cover bytes match");
    }

    private void validEpub2JpegCover() throws Exception {
        byte[] jpg = makeJpeg(64, 32);
        byte[] epub = buildEpub2("Dune", "Frank Herbert", "dune-id", "cover.jpg", "image/jpeg", jpg);
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        EpubValidationResult result = validator.validate(supplier(epub));
        assertTrue(result.ok(), "valid epub 2 should pass");
        ValidatedEpub value = result.value();
        assertEquals("Dune", value.title(), "title");
        assertEquals("Frank Herbert", value.author(), "author");
        assertEquals("dune-id", value.packageIdHint(), "packageIdHint");
        assertEquals(sha256Hex(epub), value.sha256(), "sha256");
        assertEquals("image/jpeg", value.coverMime(), "cover mime");
        assertNotNull(value.coverBytes(), "cover bytes");
        assertTrue(Arrays.equals(jpg, value.coverBytes()), "jpeg cover bytes match");
    }

    private void rejectDrm() throws Exception {
        byte[] epub = buildEpub3("T", "A", "id1", null, null, null, true, false, false, false);
        EpubValidationResult result = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(epub));
        assertFalse(result.ok(), "drm must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, result.errorCode(), "drm error");
    }

    private void rejectFixedLayout() throws Exception {
        byte[] epub = buildEpub3("T", "A", "id1", null, null, null, false, true, false, false);
        EpubValidationResult result = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(epub));
        assertFalse(result.ok(), "fixed layout must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, result.errorCode(), "fixed layout error");
    }

    private void rejectScripted() throws Exception {
        byte[] epub = buildEpub3("T", "A", "id1", null, null, null, false, false, true, false);
        EpubValidationResult result = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(epub));
        assertFalse(result.ok(), "scripted must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, result.errorCode(), "scripted error");
    }

    private void rejectSmilAndMediaOverlay() throws Exception {
        String opfWithSmilItem = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bid\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:identifier id=\"bid\">id1</dc:identifier><dc:title>T</dc:title><dc:creator>A</dc:creator>"
                + "</metadata>"
                + "<manifest>"
                + "<item id=\"n\" href=\"n.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "<item id=\"mo\" href=\"o.smil\" media-type=\"application/smil+xml\"/>"
                + "</manifest>"
                + "<spine><itemref idref=\"n\"/></spine></package>";
        byte[] epubSmil = zip(Map.of(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml", containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf", opfWithSmilItem,
                "OEBPS/n.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>n</body></html>",
                "OEBPS/o.smil", "<smil xmlns=\"http://www.w3.org/ns/SMIL\"></smil>"
        ));
        EpubValidationResult r1 = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(epubSmil));
        assertFalse(r1.ok(), "smil must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, r1.errorCode(), "smil error");

        byte[] epubOverlay = buildEpub3WithMediaOverlayProperty();
        EpubValidationResult r2 = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(epubOverlay));
        assertFalse(r2.ok(), "media-overlay property must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, r2.errorCode(), "media-overlay error");
    }

    private void rejectDoctypeEntity() throws Exception {
        byte[] containerDoctype = zip(Map.of(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml", "<!DOCTYPE foo [<!ELEMENT foo ANY>]><container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>",
                "OEBPS/content.opf", minimalOpf("T", "A", "id1", false, false, null, null)
        ));
        EpubValidationResult r1 = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(containerDoctype));
        assertFalse(r1.ok(), "doctype container must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, r1.errorCode(), "doctype container code");

        byte[] containerEntity = zip(Map.of(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml", "<?xml version=\"1.0\"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\" version=\"1.0\"><rootfiles><rootfile full-path=\"OEBPS/content.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>",
                "OEBPS/content.opf", minimalOpf("T", "A", "id1", false, false, null, null)
        ));
        EpubValidationResult r2 = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(containerEntity));
        assertFalse(r2.ok(), "entity container must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, r2.errorCode(), "entity container code");

        byte[] opfDoctype = zip(Map.of(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml", containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf", "<!DOCTYPE package SYSTEM \"x\"><package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bid\"><metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:identifier id=\"bid\">id1</dc:identifier><dc:title>T</dc:title></metadata><manifest><item id=\"n\" href=\"n.xhtml\" media-type=\"application/xhtml+xml\"/></manifest><spine><itemref idref=\"n\"/></spine></package>"
        ));
        EpubValidationResult r3 = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(opfDoctype));
        assertFalse(r3.ok(), "doctype opf must fail");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, r3.errorCode(), "doctype opf code");
    }

    private void rejectCorruptAndMissingContainer() throws Exception {
        byte[] corrupt = new byte[] { 0x50, 0x4b, 0x03, 0x04, 0x01, 0x02 };
        EpubValidationResult r1 = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(corrupt));
        assertFalse(r1.ok(), "corrupt must fail");
        assertEquals(SafeErrorCode.INVALID_EPUB, r1.errorCode(), "corrupt code");

        byte[] missingContainer = zip(Map.of("mimetype", "application/epub+zip", "OEBPS/content.opf", minimalOpf("T", "A", "id1", false, false, null, null)));
        EpubValidationResult r2 = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(missingContainer));
        assertFalse(r2.ok(), "missing container must fail");
        assertEquals(SafeErrorCode.INVALID_EPUB, r2.errorCode(), "missing container code");
    }

    private void rejectPathTraversal() throws Exception {
        byte[] epub = zip(Map.of(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml", containerXml("OEBPS/content.opf"),
                "../evil.txt", "boom",
                "OEBPS/content.opf", minimalOpf("T", "A", "id1", false, false, null, null)
        ));
        EpubValidationResult result = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(epub));
        assertFalse(result.ok(), "path traversal must fail");
        assertEquals(SafeErrorCode.INVALID_EPUB, result.errorCode(), "path traversal code");
    }

    private void rejectBudgetCaps() throws Exception {
        // Archive bytes cap
        byte[] epub = buildEpub3("T", "A", "id1", null, null, null, false, false, false, false);
        EpubBudgetLimits tinyArchive = new EpubBudgetLimits(10L, 4096, 1024L * 1024L, 1024L * 1024L, 1024L * 1024L, 1024L * 1024L, 4096, 4096, 8_000_000L);
        EpubValidationResult rArchive = new GuardedEpubValidator(tinyArchive, new HeaderImageBoundsProber()).validate(supplier(epub));
        assertFalse(rArchive.ok(), "archive cap should fail");
        assertEquals(SafeErrorCode.QUOTA_EXCEEDED, rArchive.errorCode(), "archive cap code");

        // Max entries cap
        EpubBudgetLimits tinyEntries = new EpubBudgetLimits(1024L * 1024L, 2, 1024L * 1024L, 1024L * 1024L, 1024L * 1024L, 1024L * 1024L, 4096, 4096, 8_000_000L);
        EpubValidationResult rEntries = new GuardedEpubValidator(tinyEntries, new HeaderImageBoundsProber()).validate(supplier(epub));
        assertFalse(rEntries.ok(), "entries cap should fail");
        assertEquals(SafeErrorCode.QUOTA_EXCEEDED, rEntries.errorCode(), "entries cap code");

        // Per-entry expanded cap (zip bomb style single entry)
        byte[] bomb = zipBomb(1, 4096);
        EpubBudgetLimits smallEntry = new EpubBudgetLimits(1024L * 1024L, 100, 1024L, 1024L * 1024L, 2048L, 1024L * 1024L, 4096, 4096, 8_000_000L);
        EpubValidationResult rEntry = new GuardedEpubValidator(smallEntry, new HeaderImageBoundsProber()).validate(supplier(bomb));
        assertFalse(rEntry.ok(), "entry expanded cap should fail");
        assertEquals(SafeErrorCode.QUOTA_EXCEEDED, rEntry.errorCode(), "entry expanded cap code");

        // Total expanded cap across entries
        byte[] multi = zipManyEntries(10, 512);
        EpubBudgetLimits smallTotal = new EpubBudgetLimits(1024L * 1024L, 100, 2048L, 1024L, 2048L, 1024L * 1024L, 4096, 4096, 8_000_000L);
        EpubValidationResult rTotal = new GuardedEpubValidator(smallTotal, new HeaderImageBoundsProber()).validate(supplier(multi));
        assertFalse(rTotal.ok(), "total expanded cap should fail");
        assertEquals(SafeErrorCode.QUOTA_EXCEEDED, rTotal.errorCode(), "total expanded cap code");

        // Oversized cover pixel dimensions
        byte[] hugePng = makePng(5000, 10);
        byte[] epubHugeCover = buildEpub3("T", "A", "id1", "cover.png", "image/png", hugePng, false, false, false, false);
        EpubValidationResult rCover = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber()).validate(supplier(epubHugeCover));
        assertFalse(rCover.ok(), "oversized cover should fail");
        assertEquals(SafeErrorCode.QUOTA_EXCEEDED, rCover.errorCode(), "oversized cover code");

        // Zero DB rows left for quota failure case when evaluating import (coordinator not involved, but validator leaves no side effects)
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        assertEquals(0, backend.listBooksOrderedByLastOpened().size(), "no books after failed validation");
    }

    private void duplicatePreservesProgress() throws Exception {
        byte[] epub = buildEpub3("Dune", "Frank Herbert", "pkg-dune", null, null, null, false, false, false, false);
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        ValidatedEpub validated = validator.validate(supplier(epub)).value();
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        ImportCoordinator coordinator = new ImportCoordinator(service, backend);
        FakeCoverStore covers = new FakeCoverStore();

        ImportEvaluationOutcome first = coordinator.evaluateValidatedImport(validated, "content://docs/dune-a", "com.docs", true, ImportEntryPoint.PICKER, 100L);
        assertEquals(ImportEvaluationOutcome.Status.IMPORTED, first.status(), "first import status");
        assertNotNull(first.book(), "first book");
        assertFalse(first.shouldOpenReader(), "picker should not open reader");

        // Open session and save progress.
        BridgeResult<ReaderSession> opened = service.openSession(first.book().bookId(), 110L);
        assertTrue(opened.ok(), "open session");
        BridgeResult<LibraryBookRecord> saved = service.saveLocator(opened.value().sessionId(), first.book().bookId(), "{\"href\":\"ch1.xhtml\",\"cfi\":\"/4/2\"}", 0.42, 120L);
        assertTrue(saved.ok(), "save locator");
        assertTrue(service.closeSession(opened.value().sessionId()).ok(), "close session");

        // Re-import identical bytes as different URI.
        ImportEvaluationOutcome dup = coordinator.evaluateValidatedImport(validated, "content://docs/dune-b", "com.docs", true, ImportEntryPoint.PICKER, 130L);
        assertEquals(ImportEvaluationOutcome.Status.DUPLICATE_PRESERVED, dup.status(), "duplicate status");
        assertNotNull(dup.book(), "duplicate book");
        assertEquals(first.book().bookId(), dup.book().bookId(), "same book preserved");
        assertEquals(0.42, dup.book().progress(), 0.000001, "progress preserved");
        assertEquals("{\"href\":\"ch1.xhtml\",\"cfi\":\"/4/2\"}", dup.book().locatorJson(), "locator preserved");
        assertEquals(1, backend.listBooksOrderedByLastOpened().size(), "no extra rows");
        assertEquals(0, covers.saveCount, "no cover saved for no-cover duplicate");
    }

    private void sameUriChangedBytesReplacement() throws Exception {
        byte[] v1 = buildEpub3("Book V1", "Author", "pkg-same-uri", null, null, null, false, false, false, false);
        byte[] v2 = buildEpub3("Book V2", "Author", "pkg-same-uri-v2", null, null, null, false, false, false, false);
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        ValidatedEpub val1 = validator.validate(supplier(v1)).value();
        ValidatedEpub val2 = validator.validate(supplier(v2)).value();
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        ImportCoordinator coordinator = new ImportCoordinator(service, backend);
        FakeCoverStore covers = new FakeCoverStore();

        ImportEvaluationOutcome first = coordinator.evaluateValidatedImport(val1, "content://docs/same", "com.docs", true, ImportEntryPoint.PICKER, 100L);
        assertEquals(ImportEvaluationOutcome.Status.IMPORTED, first.status(), "first import");
        BridgeResult<ReaderSession> opened = service.openSession(first.book().bookId(), 110L);
        assertTrue(opened.ok(), "open");
        assertTrue(service.saveLocator(opened.value().sessionId(), first.book().bookId(), "{\"href\":\"ch1.xhtml\"}", 0.7, 120L).ok(), "save");

        ImportEvaluationOutcome conflict = coordinator.evaluateValidatedImport(val2, "content://docs/same", "com.docs", true, ImportEntryPoint.PICKER, 130L);
        assertEquals(ImportEvaluationOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, conflict.status(), "needs replacement");
        assertNotNull(conflict.pendingToken(), "pending token");
        assertEquals(first.book().bookId(), conflict.existingBookId(), "existing book id");
        assertFalse(conflict.canAddSeparately(), "cannot add separately for same uri");

        ImportEvaluationOutcome badAdd = coordinator.resolveConflict(conflict.pendingToken(), "add_separately", covers, 140L);
        assertEquals(ImportEvaluationOutcome.Status.ERROR, badAdd.status(), "add separately rejected");
        assertEquals(SafeErrorCode.INVALID_REQUEST, badAdd.errorCode(), "invalid request");

        // Recreate conflict (previous bad action did not consume token) - but our implementation kept token? badAdd didn't remove it.
        ImportEvaluationOutcome replaced = coordinator.resolveConflict(conflict.pendingToken(), "replace", covers, 150L);
        assertEquals(ImportEvaluationOutcome.Status.IMPORTED, replaced.status(), "replaced");
        assertTrue(replaced.locatorReset(), "locator reset reported");
        assertNotNull(replaced.book(), "replaced book");
        assertEquals(val2.sha256(), replaced.book().contentSha256(), "sha updated");
        assertEquals(2, replaced.book().accessGeneration(), "generation bumped");
        assertEquals(0.0, replaced.book().progress(), 0.000001, "progress reset");
        assertNull(replaced.book().locatorJson(), "locator reset to null");
        assertFalse(replaced.shouldOpenReader(), "picker should not open reader");

        BridgeResult<LibraryBookRecord> lateSave = service.saveLocator(opened.value().sessionId(), first.book().bookId(), "{\"href\":\"old.xhtml\"}", 0.9, 160L);
        assertFalse(lateSave.ok(), "late save rejected");
        assertEquals(SafeErrorCode.UNAUTHORIZED, lateSave.errorCode(), "late save unauthorized");
        assertEquals(0, service.activeSessionCountForBook(first.book().bookId()), "sessions invalidated");
    }

    private void packageConflictChoices() throws Exception {
        byte[] a = buildEpub3("Book A", "Author", "same-pkg", null, null, null, false, false, false, false);
        byte[] b = buildEpub3("Book B", "Author", "same-pkg", null, null, null, false, false, false, false);
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        ValidatedEpub valA = validator.validate(supplier(a)).value();
        ValidatedEpub valB = validator.validate(supplier(b)).value();

        // replace
        {
            InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
            LeafLibraryService service = new LeafLibraryService(backend);
            ImportCoordinator coordinator = new ImportCoordinator(service, backend);
            FakeCoverStore covers = new FakeCoverStore();
            ImportEvaluationOutcome first = coordinator.evaluateValidatedImport(valA, "content://docs/a", "com.docs", true, ImportEntryPoint.PICKER, 100L);
            ImportEvaluationOutcome conflict = coordinator.evaluateValidatedImport(valB, "content://docs/b", "com.docs", true, ImportEntryPoint.PICKER, 110L);
            assertEquals(ImportEvaluationOutcome.Status.NEEDS_PACKAGE_CONFLICT_CHOICE, conflict.status(), "conflict");
            assertTrue(conflict.canAddSeparately(), "can add separately");
            ImportEvaluationOutcome replaced = coordinator.resolveConflict(conflict.pendingToken(), "replace", covers, 120L);
            assertEquals(ImportEvaluationOutcome.Status.IMPORTED, replaced.status(), "replaced");
            assertTrue(replaced.locatorReset(), "locator reset");
            assertEquals(1, backend.listBooksOrderedByLastOpened().size(), "one row");
            assertEquals(valB.sha256(), backend.listBooksOrderedByLastOpened().get(0).contentSha256(), "replaced sha");
        }

        // add separately
        {
            InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
            LeafLibraryService service = new LeafLibraryService(backend);
            ImportCoordinator coordinator = new ImportCoordinator(service, backend);
            FakeCoverStore covers = new FakeCoverStore();
            coordinator.evaluateValidatedImport(valA, "content://docs/a", "com.docs", true, ImportEntryPoint.PICKER, 100L);
            ImportEvaluationOutcome conflict = coordinator.evaluateValidatedImport(valB, "content://docs/b", "com.docs", true, ImportEntryPoint.PICKER, 110L);
            ImportEvaluationOutcome added = coordinator.resolveConflict(conflict.pendingToken(), "add_separately", covers, 120L);
            assertEquals(ImportEvaluationOutcome.Status.IMPORTED, added.status(), "added separately");
            assertFalse(added.locatorReset(), "not reset");
            assertEquals(2, backend.listBooksOrderedByLastOpened().size(), "two rows");
        }

        // cancel
        {
            InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
            LeafLibraryService service = new LeafLibraryService(backend);
            ImportCoordinator coordinator = new ImportCoordinator(service, backend);
            FakeCoverStore covers = new FakeCoverStore();
            coordinator.evaluateValidatedImport(valA, "content://docs/a", "com.docs", true, ImportEntryPoint.PICKER, 100L);
            ImportEvaluationOutcome conflict = coordinator.evaluateValidatedImport(valB, "content://docs/b", "com.docs", true, ImportEntryPoint.PICKER, 110L);
            ImportEvaluationOutcome cancelled = coordinator.resolveConflict(conflict.pendingToken(), "cancel", covers, 120L);
            assertEquals(ImportEvaluationOutcome.Status.CANCELLED, cancelled.status(), "cancelled");
            assertEquals(1, backend.listBooksOrderedByLastOpened().size(), "still one row");
            assertNull(backend.getBookBySha256(valB.sha256()), "new sha not committed");
        }
    }

    private void temporaryGrantFlows() throws Exception {
        byte[] epub = buildEpub3("Temp", "Author", "pkg-temp", null, null, null, false, false, false, false);
        byte[] other = buildEpub3("Other", "Author", "pkg-other", null, null, null, false, false, false, false);
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        ValidatedEpub validated = validator.validate(supplier(epub)).value();
        ValidatedEpub validatedOther = validator.validate(supplier(other)).value();

        // OPEN_WITH temp grant
        {
            InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
            LeafLibraryService service = new LeafLibraryService(backend);
            ImportCoordinator coordinator = new ImportCoordinator(service, backend);
            FakeCoverStore covers = new FakeCoverStore();
            ImportEvaluationOutcome pending = coordinator.evaluateValidatedImport(validated, "content://docs/tmp", "com.docs", false, ImportEntryPoint.OPEN_WITH, 100L);
            assertEquals(ImportEvaluationOutcome.Status.NEEDS_PERSISTENT_PICK, pending.status(), "needs persistent pick");
            assertNotNull(pending.pendingToken(), "token");
            assertEquals(0, backend.listBooksOrderedByLastOpened().size(), "zero DB rows");

            ImportEvaluationOutcome wrong = coordinator.completeTemporaryGrantRecovery(pending.pendingToken(), validatedOther, "content://docs/picked", "com.docs", true, covers, 110L);
            assertEquals(ImportEvaluationOutcome.Status.ERROR, wrong.status(), "wrong sha fails");
            assertEquals(SafeErrorCode.SOURCE_CHANGED, wrong.errorCode(), "source changed");
            assertEquals(0, backend.listBooksOrderedByLastOpened().size(), "still zero DB rows");

            ImportEvaluationOutcome recovered = coordinator.completeTemporaryGrantRecovery(pending.pendingToken(), validated, "content://docs/picked", "com.docs", true, covers, 120L);
            assertEquals(ImportEvaluationOutcome.Status.IMPORTED, recovered.status(), "recovered");
            assertTrue(recovered.shouldOpenReader(), "OPEN_WITH should open reader");
            assertEquals(1, backend.listBooksOrderedByLastOpened().size(), "one row committed");
        }

        // SHARE_TO_LEAF temp grant
        {
            InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
            LeafLibraryService service = new LeafLibraryService(backend);
            ImportCoordinator coordinator = new ImportCoordinator(service, backend);
            FakeCoverStore covers = new FakeCoverStore();
            ImportEvaluationOutcome pending = coordinator.evaluateValidatedImport(validated, "content://docs/tmp2", "com.docs", false, ImportEntryPoint.SHARE_TO_LEAF, 100L);
            assertEquals(ImportEvaluationOutcome.Status.NEEDS_PERSISTENT_PICK, pending.status(), "needs persistent pick");
            assertEquals(0, backend.listBooksOrderedByLastOpened().size(), "zero DB rows");
            ImportEvaluationOutcome recovered = coordinator.completeTemporaryGrantRecovery(pending.pendingToken(), validated, "content://docs/picked2", "com.docs", true, covers, 120L);
            assertEquals(ImportEvaluationOutcome.Status.IMPORTED, recovered.status(), "recovered");
            assertFalse(recovered.shouldOpenReader(), "SHARE_TO_LEAF should not open reader");
        }
    }

    private void manualRemovalLeavesOriginalBytes() throws Exception {
        byte[] epub = buildEpub3("Remove Me", "Author", "pkg-remove", null, null, null, false, false, false, false);
        Path temp = Files.createTempFile("leaf-original-", ".epub");
        try {
            Files.write(temp, epub);
            String before = sha256Hex(Files.readAllBytes(temp));

            GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
            ValidatedEpub validated = validator.validate(supplier(Files.readAllBytes(temp))).value();
            InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
            LeafLibraryService service = new LeafLibraryService(backend);
            ImportCoordinator coordinator = new ImportCoordinator(service, backend);
            ImportEvaluationOutcome imported = coordinator.evaluateValidatedImport(validated, "content://docs/remove", "com.docs", true, ImportEntryPoint.PICKER, 100L);
            assertEquals(ImportEvaluationOutcome.Status.IMPORTED, imported.status(), "imported");
            BridgeResult<Void> removed = service.removeBook(imported.book().bookId(), true);
            assertTrue(removed.ok(), "removed");

            String after = sha256Hex(Files.readAllBytes(temp));
            assertEquals(before, after, "original file bytes unchanged");
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void temporaryGrantCannotCommitConflictsOrUnreadableDuplicate() throws Exception {
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        ValidatedEpub v1 = validator.validate(supplier(buildEpub3("Orig", "Auth", "shared-pkg-id", null, null, null, false, false, false, false))).value();
        ValidatedEpub v2 = validator.validate(supplier(buildEpub3("Variant", "Auth", "shared-pkg-id", null, null, null, false, false, false, false))).value();

        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        ImportCoordinator coordinator = new ImportCoordinator(service, backend);
        CoverPersistCallback noopCovers = new CoverPersistCallback() {
            @Override
            public String saveCover(String bookId, String mime, byte[] bytes) { return bookId + "-c.png"; }
            @Override
            public void deleteCover(String bookId, String coverKey) { }
        };

        ImportEvaluationOutcome first = coordinator.evaluateValidatedImport(v1, "content://docs/orig", "com.docs", true, ImportEntryPoint.PICKER, 100L, noopCovers);
        assertEquals(ImportEvaluationOutcome.Status.IMPORTED, first.status(), "initial import");

        // Temporary grant with matching packageIdHint MUST require persistent pick (never queue conflict commit)
        ImportEvaluationOutcome tempConflict = coordinator.evaluateValidatedImport(v2, "content://temp/variant", "com.sender", false, ImportEntryPoint.SHARE_TO_LEAF, 110L, noopCovers);
        assertEquals(ImportEvaluationOutcome.Status.NEEDS_PERSISTENT_PICK, tempConflict.status(), "temp grant requires persistent pick before conflict");
        assertEquals(1, backend.listBooksOrderedByLastOpened().size(), "no new row created");
        ImportEvaluationOutcome tryAdd = coordinator.resolveConflict(tempConflict.pendingToken(), "add_separately", noopCovers, 111L);
        assertEquals(ImportEvaluationOutcome.Status.ERROR, tryAdd.status(), "temp token cannot add_separately");
        assertEquals(SafeErrorCode.INVALID_REQUEST, tryAdd.errorCode(), "invalid request");
        ImportEvaluationOutcome tryReplace = coordinator.resolveConflict(tempConflict.pendingToken(), "replace", noopCovers, 112L);
        assertEquals(ImportEvaluationOutcome.Status.ERROR, tryReplace.status(), "temp token cannot replace");
        assertEquals(1, backend.listBooksOrderedByLastOpened().size(), "still 1 book");

        // Temporary grant matching an unreadable PERMISSION_LOST book must require persistent pick
        assertTrue(service.markAvailability(first.book().bookId(), BookAvailability.PERMISSION_LOST, 120L).ok(), "mark permission lost");
        ImportEvaluationOutcome tempUnreadableDup = coordinator.evaluateValidatedImport(v1, "content://temp/reopen", "com.sender", false, ImportEntryPoint.OPEN_WITH, 130L, noopCovers);
        assertEquals(ImportEvaluationOutcome.Status.NEEDS_PERSISTENT_PICK, tempUnreadableDup.status(), "unreadable duplicate with temp grant needs persistent pick");
    }

    private void failedReplacementPreservesOriginalCover() throws Exception {
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        ValidatedEpub v1 = validator.validate(supplier(buildEpub3("Book V1", "Auth", "pkg-cover", "cover.png", "image/png", makePng(32, 48), false, false, false, false))).value();
        ValidatedEpub v2 = validator.validate(supplier(buildEpub3("Book V2", "Auth", "pkg-cover", "cover.png", "image/png", makePng(48, 64), false, false, false, false))).value();

        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        ImportCoordinator coordinator = new ImportCoordinator(service, backend);

        final Map<String, byte[]> coverFiles = new HashMap<String, byte[]>();
        final int[] seq = new int[] { 0 };
        CoverPersistCallback versionedCovers = new CoverPersistCallback() {
            @Override
            public String saveCover(String bookId, String mime, byte[] bytes) {
                String key = bookId + "-v" + (++seq[0]) + ".png";
                coverFiles.put(key, bytes);
                return key;
            }
            @Override
            public void deleteCover(String bookId, String coverKey) {
                coverFiles.remove(coverKey);
            }
        };

        ImportEvaluationOutcome first = coordinator.evaluateValidatedImport(v1, "content://docs/same", "com.docs", true, ImportEntryPoint.PICKER, 100L, versionedCovers);
        assertEquals(ImportEvaluationOutcome.Status.IMPORTED, first.status(), "initial import");
        String originalCoverKey = first.book().coverKey();
        assertTrue(originalCoverKey != null && coverFiles.containsKey(originalCoverKey), "original cover saved");

        ImportEvaluationOutcome pending = coordinator.evaluateValidatedImport(v2, "content://docs/same", "com.docs", true, ImportEntryPoint.PICKER, 110L, versionedCovers);
        assertEquals(ImportEvaluationOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, pending.status(), "needs replacement");

        // Force commit failure on replacement
        backend.failNextCommit();
        ImportEvaluationOutcome failed = coordinator.resolveConflict(pending.pendingToken(), "replace", versionedCovers, 120L);
        assertEquals(ImportEvaluationOutcome.Status.ERROR, failed.status(), "replacement failed");
        assertTrue(coverFiles.containsKey(originalCoverKey), "original cover preserved on rollback");
        assertEquals(1, coverFiles.size(), "new staged cover cleaned up on rollback");
    }

    private void pendingTokenCancelAndBoundedEviction() throws Exception {
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        ValidatedEpub epub = validator.validate(supplier(buildEpub3("Temp", "Auth", "pkg-temp", null, null, null, false, false, false, false))).value();

        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);
        ImportCoordinator coordinator = new ImportCoordinator(service, backend);
        CoverPersistCallback noopCovers = new CoverPersistCallback() {
            @Override
            public String saveCover(String bookId, String mime, byte[] bytes) { return bookId + "-c.png"; }
            @Override
            public void deleteCover(String bookId, String coverKey) { }
        };

        // Cancelling a temporary-grant token removes it cleanly
        ImportEvaluationOutcome temp = coordinator.evaluateValidatedImport(epub, "content://temp/a", "com.sender", false, ImportEntryPoint.SHARE_TO_LEAF, 1_000L, noopCovers);
        assertEquals(1, coordinator.pendingCount(), "one pending");
        ImportEvaluationOutcome cancelled = coordinator.resolveConflict(temp.pendingToken(), "cancel", noopCovers, 1_010L);
        assertEquals(ImportEvaluationOutcome.Status.CANCELLED, cancelled.status(), "cancelled");
        assertEquals(0, coordinator.pendingCount(), "token removed on cancel");

        // Capacity cap evicts oldest beyond 32
        String firstToken = null;
        for (int i = 0; i < 40; i++) {
            ImportEvaluationOutcome p = coordinator.evaluateValidatedImport(epub, "content://temp/" + i, "com.sender", false, ImportEntryPoint.SHARE_TO_LEAF, 2_000L + i, noopCovers);
            if (i == 0) {
                firstToken = p.pendingToken();
            }
        }
        assertTrue(coordinator.pendingCount() <= 32, "pending count bounded to 32");
        assertFalse(coordinator.hasPendingToken(firstToken), "oldest evicted");

        // TTL expiration (> 15 minutes) evicts all stale tokens
        ImportEvaluationOutcome expired = coordinator.resolveConflict("00000000-0000-4000-8000-000000000099", "cancel", noopCovers, 2_000L + (20L * 60L * 1000L));
        assertEquals(ImportEvaluationOutcome.Status.ERROR, expired.status(), "missing token");
        assertEquals(0, coordinator.pendingCount(), "all expired tokens evicted");
    }

    private void rejectMediaOverlayAttributeWithoutSmilMime() throws Exception {
        String opf = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bid\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:identifier id=\"bid\">id-mo</dc:identifier><dc:title>MO</dc:title><dc:creator>A</dc:creator>"
                + "</metadata>"
                + "<manifest>"
                + "<item id=\"n\" href=\"n.xhtml\" media-type=\"application/xhtml+xml\" media-overlay=\"mo1\"/>"
                + "</manifest>"
                + "<spine><itemref idref=\"n\"/></spine></package>";
        byte[] epub = zip(Map.of(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml", containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf", opf,
                "OEBPS/n.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>n</body></html>"
        ));
        GuardedEpubValidator validator = new GuardedEpubValidator(EpubBudgetLimits.defaults(), new HeaderImageBoundsProber());
        EpubValidationResult result = validator.validate(supplier(epub));
        assertFalse(result.ok(), "media-overlay attribute rejected");
        assertEquals(SafeErrorCode.UNSUPPORTED_EPUB, result.errorCode(), "unsupported epub code");
    }

    // --- helpers ---

    private static BoundedInputSupplier supplier(final byte[] bytes) {
        return new BoundedInputSupplier() {
            @Override
            public java.io.InputStream open() {
                return new ByteArrayInputStream(bytes);
            }
        };
    }

    private static byte[] buildEpub3(String title, String author, String id, String coverName, String coverMime, byte[] coverBytes,
                                      boolean withDrm, boolean fixedLayout, boolean scripted, boolean smil) throws IOException {
        Map<String, byte[]> entries = new HashMap<String, byte[]>();
        entries.put("mimetype", "application/epub+zip".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/container.xml", containerXml("OEBPS/content.opf").getBytes(StandardCharsets.UTF_8));
        if (withDrm) {
            entries.put("META-INF/encryption.xml", "<encryption/>".getBytes(StandardCharsets.UTF_8));
        }
        if (smil) {
            entries.put("OEBPS/overlay.smil", "<smil xmlns=\"http://www.w3.org/ns/SMIL\"/>".getBytes(StandardCharsets.UTF_8));
        }
        entries.put("OEBPS/content.opf", minimalOpf(title, author, id, fixedLayout, scripted, coverName, coverMime).getBytes(StandardCharsets.UTF_8));
        entries.put("OEBPS/nav.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>nav</body></html>".getBytes(StandardCharsets.UTF_8));
        if (coverName != null && coverBytes != null) {
            entries.put("OEBPS/" + coverName, coverBytes);
        }
        return zipBytes(entries);
    }

    private static byte[] buildEpub2(String title, String author, String id, String coverName, String coverMime, byte[] coverBytes) throws IOException {
        Map<String, byte[]> entries = new HashMap<String, byte[]>();
        entries.put("mimetype", "application/epub+zip".getBytes(StandardCharsets.UTF_8));
        entries.put("META-INF/container.xml", containerXml("OEBPS/content.opf").getBytes(StandardCharsets.UTF_8));
        String opf = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"2.0\" unique-identifier=\"bookid\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:opf=\"http://www.idpf.org/2007/opf\">"
                + "<dc:identifier id=\"bookid\">" + escapeXml(id) + "</dc:identifier>"
                + "<dc:title>" + escapeXml(title) + "</dc:title>"
                + "<dc:creator>" + escapeXml(author) + "</dc:creator>"
                + "<meta name=\"cover\" content=\"cover-item\"/>"
                + "</metadata>"
                + "<manifest>"
                + "<item id=\"cover-item\" href=\"" + escapeXml(coverName) + "\" media-type=\"" + escapeXml(coverMime) + "\"/>"
                + "<item id=\"chap1\" href=\"chap1.xhtml\" media-type=\"application/xhtml+xml\"/>"
                + "<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>"
                + "</manifest>"
                + "<spine toc=\"ncx\"><itemref idref=\"chap1\"/></spine>"
                + "</package>";
        entries.put("OEBPS/content.opf", opf.getBytes(StandardCharsets.UTF_8));
        entries.put("OEBPS/chap1.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>hi</body></html>".getBytes(StandardCharsets.UTF_8));
        entries.put("OEBPS/toc.ncx", "<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\" version=\"2005-1\"></ncx>".getBytes(StandardCharsets.UTF_8));
        entries.put("OEBPS/" + coverName, coverBytes);
        return zipBytes(entries);
    }

    private static byte[] buildEpub3WithMediaOverlayProperty() throws IOException {
        String opf = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bid\">"
                + "<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">"
                + "<dc:identifier id=\"bid\">id1</dc:identifier><dc:title>T</dc:title><dc:creator>A</dc:creator>"
                + "</metadata>"
                + "<manifest>"
                + "<item id=\"n\" href=\"n.xhtml\" media-type=\"application/xhtml+xml\" media-overlay=\"mo\"/>"
                + "<item id=\"mo\" href=\"o.smil\" media-type=\"application/smil+xml\"/>"
                + "</manifest>"
                + "<spine><itemref idref=\"n\"/></spine></package>";
        return zip(Map.of(
                "mimetype", "application/epub+zip",
                "META-INF/container.xml", containerXml("OEBPS/content.opf"),
                "OEBPS/content.opf", opf,
                "OEBPS/n.xhtml", "<html xmlns=\"http://www.w3.org/1999/xhtml\"><body>n</body></html>",
                "OEBPS/o.smil", "<smil xmlns=\"http://www.w3.org/ns/SMIL\"></smil>"
        ));
    }

    private static String minimalOpf(String title, String author, String id, boolean fixedLayout, boolean scripted, String coverName, String coverMime) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>");
        sb.append("<package xmlns=\"http://www.idpf.org/2007/opf\" version=\"3.0\" unique-identifier=\"bid\">");
        sb.append("<metadata xmlns:dc=\"http://purl.org/dc/elements/1.1/\">");
        sb.append("<dc:identifier id=\"bid\">").append(escapeXml(id)).append("</dc:identifier>");
        sb.append("<dc:title>").append(escapeXml(title)).append("</dc:title>");
        sb.append("<dc:creator>").append(escapeXml(author)).append("</dc:creator>");
        if (fixedLayout) {
            sb.append("<meta property=\"rendition:layout\">pre-paginated</meta>");
        }
        sb.append("</metadata>");
        sb.append("<manifest>");
        if (coverName != null && coverMime != null) {
            sb.append("<item id=\"cover\" href=\"").append(escapeXml(coverName)).append("\" media-type=\"").append(escapeXml(coverMime)).append("\" properties=\"cover-image\"/>");
        }
        sb.append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav");
        if (scripted) {
            sb.append(" scripted");
        }
        sb.append("\"/>");
        sb.append("</manifest>");
        sb.append("<spine><itemref idref=\"nav\"/></spine>");
        sb.append("</package>");
        return sb.toString();
    }

    private static String containerXml(String fullPath) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<container version=\"1.0\" xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                + "<rootfiles><rootfile full-path=\"" + escapeXml(fullPath) + "\" media-type=\"application/oebps-package+xml\"/></rootfiles>"
                + "</container>";
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        Map<String, byte[]> bytes = new HashMap<String, byte[]>();
        for (Map.Entry<String, String> e : entries.entrySet()) {
            bytes.put(e.getKey(), e.getValue().getBytes(StandardCharsets.UTF_8));
        }
        return zipBytes(bytes);
    }

    private static byte[] zipBytes(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(out);
        for (Map.Entry<String, byte[]> e : entries.entrySet()) {
            ZipEntry ze = new ZipEntry(e.getKey());
            zos.putNextEntry(ze);
            zos.write(e.getValue());
            zos.closeEntry();
        }
        zos.close();
        return out.toByteArray();
    }

    private static byte[] zipBomb(int entries, int expandedSize) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(out);
        byte[] payload = new byte[expandedSize];
        Arrays.fill(payload, (byte) 'A');
        for (int i = 0; i < entries; i++) {
            ZipEntry ze = new ZipEntry("big-" + i + ".txt");
            zos.putNextEntry(ze);
            zos.write(payload);
            zos.closeEntry();
        }
        // Add required epub files after big entry? not needed; validator should fail on budget first.
        zos.close();
        return out.toByteArray();
    }

    private static byte[] zipManyEntries(int count, int expandedSize) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(out);
        byte[] payload = new byte[expandedSize];
        Arrays.fill(payload, (byte) 'B');
        for (int i = 0; i < count; i++) {
            ZipEntry ze = new ZipEntry("entry-" + i + ".txt");
            zos.putNextEntry(ze);
            zos.write(payload);
            zos.closeEntry();
        }
        zos.close();
        return out.toByteArray();
    }

    private static byte[] makePng(int width, int height) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // PNG signature
        out.write(new byte[] { (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A }, 0, 8);
        // IHDR chunk: length=13
        writeInt(out, 13);
        out.write(new byte[] { 'I', 'H', 'D', 'R' }, 0, 4);
        writeInt(out, width);
        writeInt(out, height);
        out.write(new byte[] { 8, 2, 0, 0, 0 }, 0, 5); // bit depth, color type, compression, filter, interlace
        writeInt(out, 0); // CRC (not validated by our prober)
        // IEND
        writeInt(out, 0);
        out.write(new byte[] { 'I', 'E', 'N', 'D' }, 0, 4);
        writeInt(out, 0);
        return out.toByteArray();
    }

    private static byte[] makeJpeg(int width, int height) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(0xD8); // SOI
        out.write(0xFF);
        out.write(0xC0); // SOF0
        out.write(0x00);
        out.write(17); // length: 8 + 3*components
        out.write(8); // precision
        out.write((height >> 8) & 0xFF);
        out.write(height & 0xFF);
        out.write((width >> 8) & 0xFF);
        out.write(width & 0xFF);
        out.write(3); // components
        out.write(1); out.write(0x11); out.write(0);
        out.write(2); out.write(0x11); out.write(1);
        out.write(3); out.write(0x11); out.write(1);
        out.write(0xFF);
        out.write(0xD9); // EOI
        return out.toByteArray();
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] out = digest.digest(bytes);
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (int i = 0; i < out.length; i++) {
                sb.append(Character.forDigit((out[i] >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(out[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }

    private static String escapeXml(String value) {
        String s = value;
        s = s.replace("&", "&amp;");
        s = s.replace("<", "&lt;");
        s = s.replace(">", "&gt;");
        s = s.replace("\"", "&quot;");
        s = s.replace("'", "&apos;");
        return s;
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

    private static void assertEquals(long expected, long actual, String message) {
        if (expected != actual) {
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

    private static final class FakeCoverStore implements CoverPersistCallback {
        int saveCount;
        int deleteCount;
        final Map<String, byte[]> byKey = new HashMap<String, byte[]>();

        @Override
        public String saveCover(String bookId, String mime, byte[] bytes) {
            saveCount++;
            String ext = "image/png".equals(mime) ? ".png" : ("image/jpeg".equals(mime) ? ".jpg" : ".webp");
            String key = bookId + ext;
            byKey.put(key, bytes.clone());
            return key;
        }

        @Override
        public void deleteCover(String bookId, String coverKey) {
            deleteCount++;
            byKey.remove(coverKey);
        }
    }
}
