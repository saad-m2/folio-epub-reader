package org.leafreader.android.core;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.leafreader.android.core.fonts.FontAssetStorage;
import org.leafreader.android.core.fonts.FontBytesDownloader;
import org.leafreader.android.core.fonts.FontCatalog;
import org.leafreader.android.core.fonts.FontCatalogEntry;
import org.leafreader.android.core.fonts.FontCatalogManager;
import org.leafreader.android.core.fonts.FontDataPayload;
import org.leafreader.android.core.fonts.FontDownloadPolicy;
import org.leafreader.android.core.fonts.FontLicenseInfo;
import org.leafreader.android.core.fonts.FontStatusItem;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.store.InMemoryLeafStoreBackend;
import org.leafreader.android.core.store.LeafLibraryService;

public final class FontCatalogManagerTest {

    private static final String SHA_LIBERATION = "f8ace1f892b2bd9dc1792ba7f097fa7588f84fed48321480e04de5390828221f";
    private static final String SHA_ATKINSON = "7fb917c89019896d0b52ee84b7cbb3304c18cb90b19a62f5e32712bd23e97669";
    private static final String SHA_SOURCE_SERIF = "97b2d4da6e3cb494b5a1e66ae176914d852ccabef49e0c02c0df25f3e39aca0b";

    private int passed;
    private int failed;

    public static void main(String[] args) {
        FontCatalogManagerTest test = new FontCatalogManagerTest();
        test.runAll();
        System.out.println("FontCatalogManagerTest: " + test.passed + " passed, " + test.failed + " failed");
        if (test.failed > 0) {
            System.exit(1);
        }
    }

    private void runAll() {
        run("catalog pinning matches main fonts", this::catalogPinningMatchesMainFonts);
        run("bundled font available offline and no raw path leaks", this::bundledFontAvailableOffline);
        run("download is idempotent and cached", this::downloadIsIdempotentAndCached);
        run("tampered download rejected without partial files or db rows", this::tamperedDownloadRejected);
        run("tampered on-disk file is reported uninstalled without throwing", this::tamperedOnDiskReportedUninstalled);
        run("corrupt header rejected", this::corruptHeaderRejected);
        run("getFontData returns base64 payload and no raw paths", this::getFontDataReturnsPayload);
        run("unknown font id rejected", this::unknownFontIdRejected);
        run("font download policy rejects unsafe schemes, hosts, redirects, and oversize bodies", this::downloadPolicyValidation);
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

    private void catalogPinningMatchesMainFonts() {
        FontCatalog catalog = FontCatalog.create();
        assertEquals(3, catalog.entries().size(), "entry count");
        FontCatalogEntry liberation = catalog.getById("liberation-sans");
        FontCatalogEntry atkinson = catalog.getById("atkinson-hyperlegible");
        FontCatalogEntry sourceSerif = catalog.getById("source-serif-4");
        assertNotNull(liberation, "liberation entry");
        assertNotNull(atkinson, "atkinson entry");
        assertNotNull(sourceSerif, "source serif entry");

        assertEquals("Liberation Sans Reader", liberation.familyName(), "liberation family");
        assertEquals("Liberation Sans", liberation.label(), "liberation label");
        assertEquals("bundled", liberation.version(), "liberation version");
        assertNull(liberation.originUrl(), "liberation origin");
        assertEquals(SHA_LIBERATION, liberation.sha256(), "liberation sha");
        assertTrue(liberation.bundled(), "liberation bundled");
        assertEquals("fonts/LiberationSans-Regular.ttf", liberation.bundledAssetPath(), "liberation asset");
        assertEquals("SIL Open Font License 1.1", liberation.license().name(), "liberation license name");
        assertEquals("https://github.com/liberationfonts/liberation-fonts/blob/main/LICENSE", liberation.license().url(), "liberation license url");
        assertEquals("Digitized data copyright (c) 2010 Google Corporation; Copyright (c) 2012 Red Hat, Inc. Reserved Font Name: Liberation.", liberation.license().copyright(), "liberation copyright");
        assertEquals("fonts/OFL-Liberation.txt", liberation.license().licenseAssetName(), "liberation license asset");

        assertEquals("Atkinson Hyperlegible Reader", atkinson.familyName(), "atkinson family");
        assertEquals("Atkinson Hyperlegible", atkinson.label(), "atkinson label");
        assertEquals("google/fonts@1b22086d13bdbbf5ec63d01a39a49246e4ac355f", atkinson.version(), "atkinson version");
        assertEquals("https://raw.githubusercontent.com/google/fonts/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/AtkinsonHyperlegible-Regular.ttf", atkinson.originUrl(), "atkinson origin");
        assertEquals(SHA_ATKINSON, atkinson.sha256(), "atkinson sha");
        assertFalse(atkinson.bundled(), "atkinson not bundled");
        assertNull(atkinson.bundledAssetPath(), "atkinson asset null");
        assertEquals("https://github.com/google/fonts/blob/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/OFL.txt", atkinson.license().url(), "atkinson license url");
        assertEquals("Copyright 2020 Braille Institute of America, Inc.", atkinson.license().copyright(), "atkinson copyright");
        assertNull(atkinson.license().licenseAssetName(), "atkinson license asset null");

        assertEquals("Source Serif 4 Reader", sourceSerif.familyName(), "source serif family");
        assertEquals("Source Serif 4", sourceSerif.label(), "source serif label");
        assertEquals("google/fonts@7b203a635ebe80801c80f29633d4fc467cd1214e", sourceSerif.version(), "source serif version");
        assertEquals("https://raw.githubusercontent.com/google/fonts/7b203a635ebe80801c80f29633d4fc467cd1214e/ofl/sourceserif4/SourceSerif4%5Bopsz,wght%5D.ttf", sourceSerif.originUrl(), "source serif origin");
        assertEquals(SHA_SOURCE_SERIF, sourceSerif.sha256(), "source serif sha");
        assertFalse(sourceSerif.bundled(), "source serif not bundled");
        assertNull(sourceSerif.bundledAssetPath(), "source serif asset null");
        assertEquals("https://github.com/adobe-fonts/source-serif/blob/release/LICENSE.md", sourceSerif.license().url(), "source serif license url");
        assertEquals("Copyright 2014-2021 Adobe Systems Incorporated. Reserved Font Name: Source.", sourceSerif.license().copyright(), "source serif copyright");
    }

    private void bundledFontAvailableOffline() throws Exception {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        FakeStorage storage = new FakeStorage();
        byte[] liberation = validTtfBytes((byte) 0x10);
        FontCatalog catalog = testCatalog(liberation, null, null);
        storage.bundled.put("fonts/LiberationSans-Regular.ttf", liberation);
        CountingDownloader downloader = new CountingDownloader();
        FontCatalogManager manager = new FontCatalogManager(service, storage, downloader, catalog);

        BridgeResult<List<FontStatusItem>> result = manager.listFonts();
        assertTrue(result.ok(), "listFonts ok");
        FontStatusItem bundled = find(result.value(), "liberation-sans");
        assertNotNull(bundled, "bundled present");
        assertTrue(bundled.bundled(), "bundled flag");
        assertTrue(bundled.installed(), "bundled installed");
        assertEquals(0, downloader.calls, "no downloads for list");
        assertNoRawPathLeak(result.toString());
    }

    private void downloadIsIdempotentAndCached() throws Exception {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        FakeStorage storage = new FakeStorage();
        byte[] liberation = validTtfBytes((byte) 0x10);
        byte[] atkinson = validTtfBytes((byte) 0x20);
        FontCatalog catalog = testCatalog(liberation, atkinson, null);
        storage.bundled.put("fonts/LiberationSans-Regular.ttf", liberation);
        CountingDownloader downloader = new CountingDownloader();
        downloader.responses.put(urlFor(catalog, "atkinson-hyperlegible"), atkinson);
        FontCatalogManager manager = new FontCatalogManager(service, storage, downloader, catalog);

        BridgeResult<FontStatusItem> first = manager.downloadFont("atkinson-hyperlegible", 100L);
        assertTrue(first.ok(), "first download ok");
        assertTrue(first.value().installed(), "installed after first");
        assertEquals(100L, first.value().installedAt(), "installedAt from registration");
        assertEquals(1, downloader.calls, "one download call");

        BridgeResult<FontStatusItem> second = manager.downloadFont("atkinson-hyperlegible", 200L);
        assertTrue(second.ok(), "second download ok");
        assertTrue(second.value().installed(), "installed after second");
        assertEquals(100L, second.value().installedAt(), "idempotent keeps original timestamp");
        assertEquals(1, downloader.calls, "no second download call");

        String fileKey = "atkinson-hyperlegible-" + sha(atkinson) + ".ttf";
        assertTrue(storage.files.containsKey(fileKey), "font file stored");
        assertTrue(storage.files.containsKey("atkinson-hyperlegible-LICENSE.txt"), "license stored");
        String license = new String(storage.files.get("atkinson-hyperlegible-LICENSE.txt"), StandardCharsets.UTF_8);
        assertTrue(license.contains("Atkinson Hyperlegible Reader"), "license contains family");
        assertTrue(license.contains(sha(atkinson)), "license contains sha");
        assertNoRawPathLeak(first.toString());
        assertNoRawPathLeak(second.toString());

        BridgeResult<List<FontRecord>> records = service.listFonts();
        assertTrue(records.ok(), "records ok");
        assertEquals(1, records.value().size(), "one DB record");
        assertEquals(fileKey, records.value().get(0).fileKey(), "db stores opaque key");
    }

    private void tamperedDownloadRejected() {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        FakeStorage storage = new FakeStorage();
        byte[] liberation = validTtfBytes((byte) 0x10);
        byte[] atkinson = validTtfBytes((byte) 0x20);
        FontCatalog catalog = testCatalog(liberation, atkinson, null);
        storage.bundled.put("fonts/LiberationSans-Regular.ttf", liberation);
        CountingDownloader downloader = new CountingDownloader();
        downloader.responses.put(urlFor(catalog, "atkinson-hyperlegible"), badHeaderBytes());
        FontCatalogManager manager = new FontCatalogManager(service, storage, downloader, catalog);

        BridgeResult<FontStatusItem> result = manager.downloadFont("atkinson-hyperlegible", 10L);
        assertFalse(result.ok(), "tampered download fails");
        assertEquals(SafeErrorCode.HELPER_FAILED, result.errorCode(), "helper failed code");
        assertTrue(storage.files.isEmpty(), "no partial font files");
        assertTrue(storage.licenseFiles.isEmpty(), "no partial license files");

        BridgeResult<List<FontRecord>> records = service.listFonts();
        assertTrue(records.ok(), "records ok");
        assertEquals(0, records.value().size(), "no db row");
    }

    private void tamperedOnDiskReportedUninstalled() {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        FakeStorage storage = new FakeStorage();
        byte[] liberation = validTtfBytes((byte) 0x10);
        byte[] atkinson = validTtfBytes((byte) 0x20);
        FontCatalog catalog = testCatalog(liberation, atkinson, null);
        storage.bundled.put("fonts/LiberationSans-Regular.ttf", liberation);
        String fileKey = "atkinson-hyperlegible-" + sha(atkinson) + ".ttf";
        storage.files.put(fileKey, badHeaderBytes());
        service.registerFont("atkinson-hyperlegible", "Atkinson Hyperlegible Reader", FontRecord.SOURCE_DOWNLOADED, fileKey, 5L);
        CountingDownloader downloader = new CountingDownloader();
        FontCatalogManager manager = new FontCatalogManager(service, storage, downloader, catalog);

        BridgeResult<List<FontStatusItem>> result = manager.listFonts();
        assertTrue(result.ok(), "listFonts ok");
        FontStatusItem atkinsonItem = find(result.value(), "atkinson-hyperlegible");
        assertNotNull(atkinsonItem, "atkinson present");
        assertFalse(atkinsonItem.installed(), "tampered file not installed");
        assertEquals(0, downloader.calls, "no download");
    }

    private void corruptHeaderRejected() {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        FakeStorage storage = new FakeStorage();
        byte[] liberation = validTtfBytes((byte) 0x10);
        byte[] atkinson = validTtfBytes((byte) 0x20);
        FontCatalog catalog = testCatalog(liberation, atkinson, null);
        storage.bundled.put("fonts/LiberationSans-Regular.ttf", liberation);
        CountingDownloader downloader = new CountingDownloader();
        downloader.responses.put(urlFor(catalog, "atkinson-hyperlegible"), new byte[] { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12 });
        FontCatalogManager manager = new FontCatalogManager(service, storage, downloader, catalog);

        BridgeResult<FontStatusItem> result = manager.downloadFont("atkinson-hyperlegible", 10L);
        assertFalse(result.ok(), "corrupt header fails");
        assertEquals(SafeErrorCode.HELPER_FAILED, result.errorCode(), "helper failed");
        assertTrue(storage.files.isEmpty(), "no files");
    }

    private void getFontDataReturnsPayload() throws Exception {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        FakeStorage storage = new FakeStorage();
        byte[] liberation = validTtfBytes((byte) 0x10);
        FontCatalog catalog = testCatalog(liberation, null, null);
        storage.bundled.put("fonts/LiberationSans-Regular.ttf", liberation);
        CountingDownloader downloader = new CountingDownloader();
        FontCatalogManager manager = new FontCatalogManager(service, storage, downloader, catalog);

        BridgeResult<FontDataPayload> result = manager.getFontData("liberation-sans");
        assertTrue(result.ok(), "getFontData ok");
        assertEquals("liberation-sans", result.value().fontId(), "font id");
        assertEquals("Liberation Sans Reader", result.value().familyName(), "family");
        assertEquals("font/ttf", result.value().mime(), "mime");
        assertEquals(java.util.Base64.getEncoder().encodeToString(liberation), result.value().data(), "base64 data");
        assertNoRawPathLeak(result.toString());
        assertNoRawPathLeak(result.value().data());
    }

    private void unknownFontIdRejected() {
        InMemoryLeafStoreBackend store = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(store);
        FakeStorage storage = new FakeStorage();
        byte[] liberation = validTtfBytes((byte) 0x10);
        FontCatalog catalog = testCatalog(liberation, null, null);
        storage.bundled.put("fonts/LiberationSans-Regular.ttf", liberation);
        FontCatalogManager manager = new FontCatalogManager(service, storage, new CountingDownloader(), catalog);

        BridgeResult<FontStatusItem> download = manager.downloadFont("../evil", 1L);
        assertFalse(download.ok(), "download rejects unknown");
        assertEquals(SafeErrorCode.INVALID_REQUEST, download.errorCode(), "invalid request");

        BridgeResult<FontDataPayload> data = manager.getFontData("../evil");
        assertFalse(data.ok(), "getFontData rejects unknown");
        assertEquals(SafeErrorCode.INVALID_REQUEST, data.errorCode(), "invalid request");
    }

    private static FontCatalog testCatalog(byte[] liberation, byte[] atkinson, byte[] sourceSerif) {
        List<FontCatalogEntry> entries = new ArrayList<FontCatalogEntry>();
        entries.add(new FontCatalogEntry(
                "liberation-sans",
                "Liberation Sans Reader",
                "Liberation Sans",
                "bundled",
                null,
                sha(liberation),
                true,
                "fonts/LiberationSans-Regular.ttf",
                new FontLicenseInfo(
                        "SIL Open Font License 1.1",
                        "https://github.com/liberationfonts/liberation-fonts/blob/main/LICENSE",
                        "Copyright 2010 Google Corporation; Copyright 2012 Red Hat, Inc.",
                        "fonts/OFL-Liberation.txt")));
        if (atkinson != null) {
            entries.add(new FontCatalogEntry(
                    "atkinson-hyperlegible",
                    "Atkinson Hyperlegible Reader",
                    "Atkinson Hyperlegible",
                    "test-version",
                    "https://raw.githubusercontent.com/google/fonts/test/ofl/atkinsonhyperlegible/AtkinsonHyperlegible-Regular.ttf",
                    sha(atkinson),
                    false,
                    null,
                    new FontLicenseInfo(
                            "SIL Open Font License 1.1",
                            "https://github.com/google/fonts/blob/test/ofl/atkinsonhyperlegible/OFL.txt",
                            "Copyright 2020 Braille Institute of America, Inc.",
                            null)));
        }
        if (sourceSerif != null) {
            entries.add(new FontCatalogEntry(
                    "source-serif-4",
                    "Source Serif 4 Reader",
                    "Source Serif 4",
                    "test-version-2",
                    "https://raw.githubusercontent.com/google/fonts/test/ofl/sourceserif4/SourceSerif4.ttf",
                    sha(sourceSerif),
                    false,
                    null,
                    new FontLicenseInfo(
                            "SIL Open Font License 1.1",
                            "https://github.com/adobe-fonts/source-serif/blob/release/LICENSE.md",
                            "Copyright 2014-2021 Adobe Systems Incorporated. Reserved Font Name: Source.",
                            null)));
        }
        return FontCatalog.of(entries);
    }

    private void downloadPolicyValidation() throws IOException {
        URI okUri = FontDownloadPolicy.validateDownloadUri(
                "https://raw.githubusercontent.com/google/fonts/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/AtkinsonHyperlegible-Regular.ttf");
        assertEquals("raw.githubusercontent.com", okUri.getHost(), "pinned host accepted");

        assertThrowsIo("non-https rejected", () ->
                FontDownloadPolicy.validateDownloadUri("http://raw.githubusercontent.com/google/fonts/a.ttf"));
        assertThrowsIo("unpinned host rejected", () ->
                FontDownloadPolicy.validateDownloadUri("https://example.com/font.ttf"));
        assertThrowsIo("host suffix spoof rejected", () ->
                FontDownloadPolicy.validateDownloadUri("https://raw.githubusercontent.com.evil.example/font.ttf"));
        assertThrowsIo("userinfo rejected", () ->
                FontDownloadPolicy.validateDownloadUri("https://user@raw.githubusercontent.com/font.ttf"));
        assertThrowsIo("explicit port rejected", () ->
                FontDownloadPolicy.validateDownloadUri("https://raw.githubusercontent.com:8443/font.ttf"));
        assertThrowsIo("fragment rejected", () ->
                FontDownloadPolicy.validateDownloadUri("https://raw.githubusercontent.com/font.ttf#frag"));

        FontDownloadPolicy.validateResponseStatus(200);
        assertThrowsIo("redirect 301 rejected", () -> FontDownloadPolicy.validateResponseStatus(301));
        assertThrowsIo("redirect 302 rejected", () -> FontDownloadPolicy.validateResponseStatus(302));
        assertThrowsIo("redirect 307 rejected", () -> FontDownloadPolicy.validateResponseStatus(307));
        assertThrowsIo("not found 404 rejected", () -> FontDownloadPolicy.validateResponseStatus(404));

        FontDownloadPolicy.validateContentLength(-1L, FontCatalogManager.MAX_FONT_BYTES);
        FontDownloadPolicy.validateContentLength(FontCatalogManager.MAX_FONT_BYTES, FontCatalogManager.MAX_FONT_BYTES);
        assertThrowsIo("oversize content-length rejected", () ->
                FontDownloadPolicy.validateContentLength((long) FontCatalogManager.MAX_FONT_BYTES + 1L, FontCatalogManager.MAX_FONT_BYTES));

        FontDownloadPolicy.validateDownloadedTotal(64L, 64);
        FontDownloadPolicy.validateDownloadedTotal(-1L, 64);
        assertThrowsIo("truncated body rejected", () -> FontDownloadPolicy.validateDownloadedTotal(64L, 32));
        assertThrowsIo("empty body rejected", () -> FontDownloadPolicy.validateDownloadedTotal(-1L, 0));
    }

    private static void assertThrowsIo(String message, ThrowingRunnable action) {
        try {
            action.run();
        } catch (IOException expected) {
            return;
        } catch (Exception other) {
            throw new AssertionError(message + ": expected IOException but got " + other.getClass().getName());
        }
        throw new AssertionError(message + ": expected IOException");
    }

    private static FontStatusItem find(List<FontStatusItem> items, String fontId) {
        if (items == null) {
            return null;
        }
        for (FontStatusItem item : items) {
            if (item != null && fontId.equals(item.fontId())) {
                return item;
            }
        }
        return null;
    }

    private static String urlFor(FontCatalog catalog, String fontId) {
        FontCatalogEntry entry = catalog.getById(fontId);
        return entry == null ? null : entry.originUrl();
    }

    private static void assertNoRawPathLeak(String value) {
        if (value == null) {
            return;
        }
        String lower = value.toLowerCase();
        if (lower.contains("c:\\") || lower.contains("/data/") || lower.contains("\\users\\") || lower.contains("file://")) {
            throw new AssertionError("raw path leaked: " + value);
        }
    }

    private static byte[] badHeaderBytes() {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i + 1);
        }
        return bytes;
    }

    private static byte[] validTtfBytes(byte seed) {
        byte[] bytes = new byte[64];
        bytes[0] = 0x00;
        bytes[1] = 0x01;
        bytes[2] = 0x00;
        bytes[3] = 0x00;
        for (int i = 4; i < bytes.length; i++) {
            bytes[i] = (byte) (seed + i);
        }
        return bytes;
    }

    private static String sha(byte[] bytes) {
        return FontCatalogManager.sha256Hex(bytes);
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

    private static void assertNull(Object value, String message) {
        if (value != null) {
            throw new AssertionError(message + ": expected null but was " + value);
        }
    }

    private static void assertNotNull(Object value, String message) {
        if (value == null) {
            throw new AssertionError(message + ": expected non-null");
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class CountingDownloader implements FontBytesDownloader {
        final Map<String, byte[]> responses = new HashMap<String, byte[]>();
        int calls;

        @Override
        public byte[] download(String originUrl) throws IOException {
            calls++;
            byte[] bytes = responses.get(originUrl);
            if (bytes == null) {
                throw new IOException("no fixture");
            }
            return Arrays.copyOf(bytes, bytes.length);
        }
    }

    private static final class FakeStorage implements FontAssetStorage {
        final Map<String, byte[]> bundled = new HashMap<String, byte[]>();
        final Map<String, byte[]> files = new HashMap<String, byte[]>();
        final Map<String, String> licenseFiles = new HashMap<String, String>();

        @Override
        public byte[] readBundledAsset(String assetPath) throws IOException {
            byte[] bytes = bundled.get(assetPath);
            if (bytes == null) {
                throw new IOException("missing bundled");
            }
            return Arrays.copyOf(bytes, bytes.length);
        }

        @Override
        public boolean exists(String fileKey) {
            return files.containsKey(fileKey);
        }

        @Override
        public byte[] read(String fileKey) throws IOException {
            byte[] bytes = files.get(fileKey);
            if (bytes == null) {
                throw new IOException("missing");
            }
            return Arrays.copyOf(bytes, bytes.length);
        }

        @Override
        public void writeAtomically(String fileKey, byte[] bytes) throws IOException {
            if (fileKey == null || fileKey.isBlank()) {
                throw new IOException("bad key");
            }
            files.put(fileKey, Arrays.copyOf(bytes, bytes.length));
        }

        @Override
        public void deleteIfPresent(String fileKey) {
            files.remove(fileKey);
            licenseFiles.remove(fileKey);
        }

        @Override
        public void writeLicenseAtomically(String fileKey, String text) throws IOException {
            if (fileKey == null || fileKey.isBlank()) {
                throw new IOException("bad key");
            }
            licenseFiles.put(fileKey, text);
            files.put(fileKey, text.getBytes(StandardCharsets.UTF_8));
        }
    }
}
