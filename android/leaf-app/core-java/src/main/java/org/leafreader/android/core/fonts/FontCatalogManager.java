package org.leafreader.android.core.fonts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.store.LeafLibraryService;

public final class FontCatalogManager {
    public static final int MAX_FONT_BYTES = 10 * 1024 * 1024;

    private static final String SOURCE_BUNDLED = FontRecord.SOURCE_BUNDLED;
    private static final String SOURCE_DOWNLOADED = FontRecord.SOURCE_DOWNLOADED;
    private static final String MIME_TTF = "font/ttf";

    private final LeafLibraryService libraryService;
    private final FontAssetStorage assetStorage;
    private final FontBytesDownloader downloader;
    private final FontCatalog catalog;
    private final Object downloadLock = new Object();

    public FontCatalogManager(
            LeafLibraryService libraryService,
            FontAssetStorage assetStorage,
            FontBytesDownloader downloader) {
        this(libraryService, assetStorage, downloader, FontCatalog.create());
    }

    public FontCatalogManager(
            LeafLibraryService libraryService,
            FontAssetStorage assetStorage,
            FontBytesDownloader downloader,
            FontCatalog catalog) {
        this.libraryService = Objects.requireNonNull(libraryService, "libraryService");
        this.assetStorage = Objects.requireNonNull(assetStorage, "assetStorage");
        this.downloader = Objects.requireNonNull(downloader, "downloader");
        this.catalog = Objects.requireNonNull(catalog, "catalog");
    }

    public static boolean isValidTtfHeader(byte[] bytes) {
        if (bytes == null || bytes.length < 12 || bytes.length > MAX_FONT_BYTES) {
            return false;
        }
        if (bytes[0] == 0x00 && bytes[1] == 0x01 && bytes[2] == 0x00 && bytes[3] == 0x00) {
            return true;
        }
        if (bytes[0] == 'O' && bytes[1] == 'T' && bytes[2] == 'T' && bytes[3] == 'O') {
            return true;
        }
        if (bytes[0] == 't' && bytes[1] == 'r' && bytes[2] == 'u' && bytes[3] == 'e') {
            return true;
        }
        return bytes[0] == 't' && bytes[1] == 't' && bytes[2] == 'c' && bytes[3] == 'f';
    }

    public BridgeResult<List<FontStatusItem>> listFonts() {
        String cid = newCorrelationId();
        BridgeResult<List<FontRecord>> recordsResult = libraryService.listFonts();
        if (!recordsResult.ok()) {
            return BridgeResult.error(recordsResult.errorCode(), cid);
        }
        Map<String, FontRecord> recordsById = new HashMap<String, FontRecord>();
        for (FontRecord record : recordsResult.value()) {
            if (record != null && record.fontId() != null) {
                recordsById.put(record.fontId(), record);
            }
        }

        List<FontStatusItem> items = new ArrayList<FontStatusItem>();
        for (FontCatalogEntry entry : catalog.entries()) {
            FontRecord record = recordsById.get(entry.fontId());
            boolean installed = false;
            long installedAt = 0L;
            if (entry.bundled()) {
                installed = isBundledInstalled(entry);
                if (record != null) {
                    installedAt = record.installedAtEpochMs();
                }
            } else {
                installed = isDownloadedInstalled(entry);
                if (installed && record != null) {
                    installedAt = record.installedAtEpochMs();
                }
            }
            items.add(new FontStatusItem(
                    entry.fontId(),
                    entry.familyName(),
                    entry.label(),
                    entry.bundled() ? SOURCE_BUNDLED : SOURCE_DOWNLOADED,
                    entry.bundled(),
                    installed,
                    installedAt,
                    entry.license()));
        }
        return BridgeResult.ok(items, cid);
    }

    public BridgeResult<FontStatusItem> downloadFont(String fontId, long nowEpochMs) {
        String cid = newCorrelationId();
        FontCatalogEntry entry = catalog.getById(fontId);
        if (entry == null || !isValidCatalogEntryForRequest(entry)) {
            return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
        }
        if (nowEpochMs < 0L) {
            return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
        }

        synchronized (downloadLock) {
            if (entry.bundled()) {
                if (!isBundledInstalled(entry)) {
                    return BridgeResult.error(SafeErrorCode.SERVICE_UNAVAILABLE, cid);
                }
                BridgeResult<FontStatusItem> ensured = ensureRecord(entry, nowEpochMs, cid);
                if (!ensured.ok()) {
                    return ensured;
                }
                return BridgeResult.ok(ensured.value(), cid);
            }

            if (isDownloadedInstalled(entry)) {
                BridgeResult<FontStatusItem> ensured = ensureRecord(entry, nowEpochMs, cid);
                if (!ensured.ok()) {
                    return ensured;
                }
                FontRecord existing = findRecord(entry.fontId());
                long installedAt = existing == null ? 0L : existing.installedAtEpochMs();
                return BridgeResult.ok(statusItem(entry, true, installedAt), cid);
            }

            final byte[] bytes;
            try {
                bytes = downloader.download(entry.originUrl());
            } catch (IOException e) {
                return BridgeResult.error(SafeErrorCode.SERVICE_UNAVAILABLE, cid);
            } catch (RuntimeException e) {
                return BridgeResult.error(SafeErrorCode.SERVICE_UNAVAILABLE, cid);
            }

            if (!isValidTtfHeader(bytes) || !sha256Hex(bytes).equals(entry.sha256())) {
                cleanupPartial(entry);
                return BridgeResult.error(SafeErrorCode.HELPER_FAILED, cid);
            }

            String fileKey = fileKey(entry);
            String licenseKey = licenseKey(entry);
            try {
                assetStorage.writeAtomically(fileKey, bytes);
                try {
                    assetStorage.writeLicenseAtomically(licenseKey, buildLicenseText(entry));
                } catch (Exception e) {
                    safeDelete(fileKey);
                    safeDelete(licenseKey);
                    return BridgeResult.error(SafeErrorCode.SERVICE_UNAVAILABLE, cid);
                }
            } catch (IOException e) {
                safeDelete(fileKey);
                safeDelete(licenseKey);
                return BridgeResult.error(SafeErrorCode.SERVICE_UNAVAILABLE, cid);
            } catch (RuntimeException e) {
                safeDelete(fileKey);
                safeDelete(licenseKey);
                return BridgeResult.error(SafeErrorCode.SERVICE_UNAVAILABLE, cid);
            }

            BridgeResult<FontRecord> reg = libraryService.registerFont(
                    entry.fontId(),
                    entry.familyName(),
                    SOURCE_DOWNLOADED,
                    fileKey,
                    nowEpochMs);
            if (!reg.ok()) {
                safeDelete(fileKey);
                safeDelete(licenseKey);
                return BridgeResult.error(reg.errorCode(), cid);
            }
            return BridgeResult.ok(statusItem(entry, true, reg.value().installedAtEpochMs()), cid);
        }
    }

    public BridgeResult<FontDataPayload> getFontData(String fontId) {
        String cid = newCorrelationId();
        FontCatalogEntry entry = catalog.getById(fontId);
        if (entry == null || !isValidCatalogEntryForRequest(entry)) {
            return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
        }
        byte[] bytes;
        if (entry.bundled()) {
            try {
                bytes = assetStorage.readBundledAsset(entry.bundledAssetPath());
            } catch (IOException e) {
                return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
            } catch (RuntimeException e) {
                return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
            }
        } else {
            String key = fileKey(entry);
            if (!assetStorage.exists(key)) {
                return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
            }
            try {
                bytes = assetStorage.read(key);
            } catch (IOException e) {
                return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
            } catch (RuntimeException e) {
                return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
            }
        }
        if (!isValidTtfHeader(bytes) || !sha256Hex(bytes).equals(entry.sha256())) {
            if (!entry.bundled()) {
                cleanupPartial(entry);
            }
            return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
        }
        String data = Base64.getEncoder().encodeToString(bytes);
        return BridgeResult.ok(new FontDataPayload(entry.fontId(), entry.familyName(), MIME_TTF, data), cid);
    }

    private BridgeResult<FontStatusItem> ensureRecord(FontCatalogEntry entry, long nowEpochMs, String cid) {
        FontRecord existing = findRecord(entry.fontId());
        String sourceKind = entry.bundled() ? SOURCE_BUNDLED : SOURCE_DOWNLOADED;
        String fileKey = entry.bundled() ? entry.bundledAssetPath() : fileKey(entry);
        if (existing != null
                && entry.fontId().equals(existing.fontId())
                && entry.familyName().equals(existing.familyName())
                && sourceKind.equals(existing.sourceKind())
                && fileKey.equals(existing.fileKey())) {
            return BridgeResult.ok(statusItem(entry, true, existing.installedAtEpochMs()), cid);
        }
        BridgeResult<FontRecord> reg = libraryService.registerFont(
                entry.fontId(),
                entry.familyName(),
                sourceKind,
                fileKey,
                nowEpochMs);
        if (!reg.ok()) {
            return BridgeResult.error(reg.errorCode(), cid);
        }
        return BridgeResult.ok(statusItem(entry, true, reg.value().installedAtEpochMs()), cid);
    }

    private FontRecord findRecord(String fontId) {
        BridgeResult<List<FontRecord>> result = libraryService.listFonts();
        if (!result.ok() || result.value() == null) {
            return null;
        }
        for (FontRecord record : result.value()) {
            if (record != null && fontId.equals(record.fontId())) {
                return record;
            }
        }
        return null;
    }

    private boolean isBundledInstalled(FontCatalogEntry entry) {
        try {
            byte[] bytes = assetStorage.readBundledAsset(entry.bundledAssetPath());
            return isValidTtfHeader(bytes) && sha256Hex(bytes).equals(entry.sha256());
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isDownloadedInstalled(FontCatalogEntry entry) {
        try {
            String key = fileKey(entry);
            if (!assetStorage.exists(key)) {
                return false;
            }
            byte[] bytes = assetStorage.read(key);
            return isValidTtfHeader(bytes) && sha256Hex(bytes).equals(entry.sha256());
        } catch (Exception e) {
            return false;
        }
    }

    private void cleanupPartial(FontCatalogEntry entry) {
        if (entry == null || entry.bundled()) {
            return;
        }
        safeDelete(fileKey(entry));
        safeDelete(licenseKey(entry));
        // Best-effort DB cleanup; no-op if record does not exist.
        try {
            libraryService.removeFont(entry.fontId());
        } catch (RuntimeException ignored) {
            // no-op
        }
    }

    private void safeDelete(String fileKey) {
        try {
            assetStorage.deleteIfPresent(fileKey);
        } catch (Exception ignored) {
            // no-op
        }
    }

    private static FontStatusItem statusItem(FontCatalogEntry entry, boolean installed, long installedAt) {
        return new FontStatusItem(
                entry.fontId(),
                entry.familyName(),
                entry.label(),
                entry.bundled() ? SOURCE_BUNDLED : SOURCE_DOWNLOADED,
                entry.bundled(),
                installed,
                installedAt,
                entry.license());
    }

    private static boolean isValidCatalogEntryForRequest(FontCatalogEntry entry) {
        return entry != null && entry.fontId() != null && !entry.fontId().isBlank();
    }

    private static String fileKey(FontCatalogEntry entry) {
        return entry.fontId() + "-" + entry.sha256() + ".ttf";
    }

    private static String licenseKey(FontCatalogEntry entry) {
        return entry.fontId() + "-LICENSE.txt";
    }

    private static String buildLicenseText(FontCatalogEntry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append("Font ID: ").append(entry.fontId()).append('\n');
        sb.append("Family: ").append(entry.familyName()).append('\n');
        sb.append("Version: ").append(entry.version()).append('\n');
        if (entry.originUrl() != null) {
            sb.append("Origin: ").append(entry.originUrl()).append('\n');
        }
        sb.append("SHA-256: ").append(entry.sha256()).append('\n');
        sb.append("License: ").append(entry.license().name()).append('\n');
        sb.append("License URL: ").append(entry.license().url()).append('\n');
        sb.append("Copyright: ").append(entry.license().copyright()).append('\n');
        return sb.toString();
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] out = digest.digest(bytes);
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (int i = 0; i < out.length; i++) {
                int v = out[i] & 0xff;
                if (v < 16) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String newCorrelationId() {
        return UUID.randomUUID().toString();
    }
}