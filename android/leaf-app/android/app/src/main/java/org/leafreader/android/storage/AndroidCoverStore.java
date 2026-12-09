package org.leafreader.android.storage;

import android.content.Context;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

public final class AndroidCoverStore {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern VERSIONED_KEY_SUFFIX = Pattern.compile("^-[0-9a-f]{8}\\.(png|jpg|webp)$");

    private final File coversDir;
    private final long maxCoverBytes;

    public AndroidCoverStore(Context context, long maxCoverBytes) {
        Objects.requireNonNull(context, "context");
        if (maxCoverBytes <= 0L) {
            throw new IllegalArgumentException("maxCoverBytes must be > 0");
        }
        this.coversDir = new File(context.getApplicationContext().getNoBackupFilesDir(), "covers");
        this.maxCoverBytes = maxCoverBytes;
    }

    public String saveCover(String bookId, String mime, byte[] bytes) throws IOException {
        String safeBookId = requireUuid(bookId);
        String ext = extensionForMime(mime);
        if (bytes == null || bytes.length == 0 || (long) bytes.length > maxCoverBytes) {
            throw new IOException("Cover bytes are invalid.");
        }
        ensureDir();
        String nonce = UUID.randomUUID().toString().substring(0, 8).toLowerCase(Locale.ROOT);
        String key = safeBookId + "-" + nonce + ext;
        File target = safeTargetFile(key);
        File temp = File.createTempFile("cover-", ".tmp", coversDir);
        boolean success = false;
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("Unable to replace cover.");
            }
            if (!temp.renameTo(target)) {
                throw new IOException("Unable to persist cover.");
            }
            success = true;
            return key;
        } finally {
            if (!success && temp.exists()) {
                // best effort
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    public String readCoverDataUrl(String bookId, String mime, String coverKey) throws IOException {
        String safeBookId = requireUuid(bookId);
        String safeMime = requireSupportedMime(mime);
        String safeKey = requireCoverKeyForBook(safeBookId, coverKey);
        File file = safeTargetFile(safeKey);
        if (!file.exists() || !file.isFile()) {
            return null;
        }
        long len = file.length();
        if (len <= 0L || len > maxCoverBytes) {
            return null;
        }
        byte[] bytes = readBytesCapped(file, maxCoverBytes);
        if (bytes == null) {
            return null;
        }
        String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
        return "data:" + safeMime + ";base64," + b64;
    }

    public void deleteCover(String bookId, String coverKey) throws IOException {
        String safeBookId = requireUuid(bookId);
        String safeKey = requireCoverKeyForBook(safeBookId, coverKey);
        File file = safeTargetFile(safeKey);
        if (file.exists() && !file.delete()) {
            throw new IOException("Unable to delete cover.");
        }
    }

    public void deleteCoverIfPresent(String bookId, String coverKey) {
        if (coverKey == null || coverKey.isBlank()) {
            return;
        }
        try {
            deleteCover(bookId, coverKey);
        } catch (Exception ignored) {
            // Best effort.
        }
    }

    private void ensureDir() throws IOException {
        if (coversDir.exists()) {
            if (!coversDir.isDirectory()) {
                throw new IOException("Covers directory is unavailable.");
            }
            return;
        }
        if (!coversDir.mkdirs() && !coversDir.isDirectory()) {
            throw new IOException("Covers directory could not be created.");
        }
    }

    private File safeTargetFile(String key) throws IOException {
        File target = new File(coversDir, key);
        String root = coversDir.getCanonicalPath();
        String candidate = target.getCanonicalPath();
        String prefix = root.endsWith(File.separator) ? root : (root + File.separator);
        if (!candidate.startsWith(prefix)) {
            throw new IOException("Cover path is invalid.");
        }
        return target;
    }

    private static byte[] readBytesCapped(File file, long maxBytes) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long total = 0L;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += (long) read;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static String requireUuid(String value) {
        if (value == null || !UUID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("bookId must be a valid UUID");
        }
        return value;
    }

    private static String requireSupportedMime(String mime) {
        if (mime == null) {
            throw new IllegalArgumentException("mime is required");
        }
        String normalized = mime.toLowerCase(Locale.ROOT).trim();
        if ("image/jpeg".equals(normalized) || "image/png".equals(normalized) || "image/webp".equals(normalized)) {
            return normalized;
        }
        throw new IllegalArgumentException("Unsupported cover mime");
    }

    private static String extensionForMime(String mime) {
        String normalized = requireSupportedMime(mime);
        if ("image/png".equals(normalized)) {
            return ".png";
        }
        if ("image/webp".equals(normalized)) {
            return ".webp";
        }
        return ".jpg";
    }

    private static String requireCoverKeyForBook(String bookId, String coverKey) {
        if (coverKey == null || coverKey.isBlank()) {
            throw new IllegalArgumentException("coverKey is required");
        }
        if (coverKey.indexOf('/') >= 0 || coverKey.indexOf('\\') >= 0 || coverKey.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("coverKey is invalid");
        }
        String expectedPng = bookId + ".png";
        String expectedJpg = bookId + ".jpg";
        String expectedWebp = bookId + ".webp";
        if (expectedPng.equals(coverKey) || expectedJpg.equals(coverKey) || expectedWebp.equals(coverKey)) {
            return coverKey;
        }
        if (coverKey.startsWith(bookId)) {
            String suffix = coverKey.substring(bookId.length());
            if (VERSIONED_KEY_SUFFIX.matcher(suffix).matches()) {
                return coverKey;
            }
        }
        throw new IllegalArgumentException("coverKey is invalid");
    }
}
