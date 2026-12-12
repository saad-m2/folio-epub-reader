package org.leafreader.android.storage;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.leafreader.android.core.fonts.FontAssetStorage;
import org.leafreader.android.core.fonts.FontCatalogManager;

public final class AndroidFontStore implements FontAssetStorage {

    private final AssetManager assets;
    private final File fontsDir;

    public AndroidFontStore(Context context) {
        Objects.requireNonNull(context, "context");
        Context app = context.getApplicationContext();
        this.assets = app.getAssets();
        this.fontsDir = new File(app.getFilesDir(), "fonts");
    }

    @Override
    public byte[] readBundledAsset(String assetPath) throws IOException {
        String safe = requireRelativeKey(assetPath, "assetPath");
        ensureNoParentEscape(safe);
        InputStream in = null;
        try {
            in = assets.open(safe);
            return readCapped(in, FontCatalogManager.MAX_FONT_BYTES);
        } finally {
            closeQuietly(in);
        }
    }

    @Override
    public boolean exists(String fileKey) {
        try {
            File file = safeFile(fileKey);
            return file.exists() && file.isFile();
        } catch (IOException e) {
            return false;
        }
    }

    @Override
    public byte[] read(String fileKey) throws IOException {
        File file = safeFile(fileKey);
        if (!file.exists() || !file.isFile()) {
            throw new IOException("Font file is missing.");
        }
        long len = file.length();
        if (len <= 0L || len > (long) FontCatalogManager.MAX_FONT_BYTES) {
            throw new IOException("Font file is invalid.");
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            return readCapped(in, FontCatalogManager.MAX_FONT_BYTES);
        } finally {
            closeQuietly(in);
        }
    }

    @Override
    public void writeAtomically(String fileKey, byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > FontCatalogManager.MAX_FONT_BYTES) {
            throw new IOException("Font bytes are invalid.");
        }
        ensureDir();
        File target = safeFile(fileKey);
        File temp = File.createTempFile("font-", ".tmp", fontsDir);
        boolean success = false;
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("Unable to replace font file.");
            }
            if (!temp.renameTo(target)) {
                throw new IOException("Unable to persist font file.");
            }
            success = true;
        } finally {
            if (!success && temp.exists()) {
                // best effort
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    @Override
    public void deleteIfPresent(String fileKey) throws IOException {
        File file = safeFile(fileKey);
        if (file.exists() && !file.delete()) {
            throw new IOException("Unable to delete font file.");
        }
    }

    @Override
    public void writeLicenseAtomically(String fileKey, String text) throws IOException {
        if (text == null || text.isBlank()) {
            throw new IOException("License text is invalid.");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > 64 * 1024) {
            throw new IOException("License text is invalid.");
        }
        ensureDir();
        File target = safeFile(fileKey);
        File temp = File.createTempFile("font-license-", ".tmp", fontsDir);
        boolean success = false;
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes);
                out.flush();
                out.getFD().sync();
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("Unable to replace font license file.");
            }
            if (!temp.renameTo(target)) {
                throw new IOException("Unable to persist font license file.");
            }
            success = true;
        } finally {
            if (!success && temp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                temp.delete();
            }
        }
    }

    private void ensureDir() throws IOException {
        if (fontsDir.exists()) {
            if (!fontsDir.isDirectory()) {
                throw new IOException("Font directory is unavailable.");
            }
            return;
        }
        if (!fontsDir.mkdirs() && !fontsDir.isDirectory()) {
            throw new IOException("Font directory could not be created.");
        }
    }

    private File safeFile(String fileKey) throws IOException {
        String safe = requireRelativeKey(fileKey, "fileKey");
        ensureNoParentEscape(safe);
        if (safe.indexOf('/') >= 0 || safe.indexOf('\\') >= 0) {
            throw new IOException("Font file key is invalid.");
        }
        ensureDir();
        File target = new File(fontsDir, safe);
        String root = fontsDir.getCanonicalPath();
        String candidate = target.getCanonicalPath();
        String prefix = root.endsWith(File.separator) ? root : (root + File.separator);
        if (!candidate.startsWith(prefix)) {
            throw new IOException("Font path is invalid.");
        }
        return target;
    }

    private static String requireRelativeKey(String value, String name) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException(name + " is required.");
        }
        if (value.indexOf('\0') >= 0) {
            throw new IOException(name + " is invalid.");
        }
        return value;
    }

    private static void ensureNoParentEscape(String value) throws IOException {
        if (value.startsWith("/") || value.startsWith("\\")) {
            throw new IOException("Font path is invalid.");
        }
        String[] parts = value.split("[/\\\\]");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part == null || part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                throw new IOException("Font path is invalid.");
            }
        }
    }

    private static byte[] readCapped(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Font file is too large.");
            }
            out.write(buffer, 0, read);
        }
        if (total == 0) {
            throw new IOException("Font file is empty.");
        }
        return out.toByteArray();
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (IOException ignored) {
            // No sensitive details.
        }
    }
}