package org.leafreader.android.update;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.leafreader.android.BuildConfig;
import org.leafreader.android.core.updates.AndroidUpdatePolicy;

public final class AndroidAppUpdater {

    private static final int CONNECT_TIMEOUT_MS = 20_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final String UPDATES_DIR_NAME = "updates";
    private static final String PENDING_APK_NAME = "pending-update.apk";
    private static final String TEMP_APK_NAME = "pending-update.apk.tmp";
    private static final String APK_MIME = "application/vnd.android.package-archive";
    private static final String FAILURE_MESSAGE =
            "Could not check for or download the update. Check your connection and try again.";

    private final Context appContext;
    private final Object lock = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private String state = "idle";
    private String latestVersion;
    private String releaseNotes;
    private String expectedSha256;
    private long downloadedBytes;
    private long totalBytes;
    private String message;
    private boolean destroyed;

    public AndroidAppUpdater(Context context) {
        this.appContext = context.getApplicationContext();
        cleanupStaleUpdates();
    }

    public JSObject getStatus() {
        synchronized (lock) {
            return buildStatusLocked();
        }
    }

    public JSObject checkAndDownload() {
        synchronized (lock) {
            if (destroyed) {
                return buildStatusLocked();
            }
            if ("checking".equals(state) || "downloading".equals(state)) {
                return buildStatusLocked();
            }
            state = "checking";
            message = null;
            downloadedBytes = 0L;
            totalBytes = 0L;
            executor.execute(this::runCheckAndDownload);
            return buildStatusLocked();
        }
    }

    public JSObject installUpdate(Activity activity) {
        final File apkFile;
        final String sha;
        synchronized (lock) {
            if (destroyed) {
                return buildStatusLocked();
            }
            if (!"ready".equals(state) && !"permission_required".equals(state) && !"installing".equals(state)) {
                return buildStatusLocked();
            }
            apkFile = pendingApkFile();
            sha = expectedSha256;
        }

        if (activity == null || !apkFile.isFile() || sha == null || !verifyDownloadedApk(apkFile, sha)) {
            synchronized (lock) {
                clearPendingApkLocked();
                state = "error";
                message = "The downloaded update could not be verified. Check for updates again.";
                return buildStatusLocked();
            }
        }

        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            Intent settingsIntent = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + appContext.getPackageName()));
            settingsIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                activity.startActivity(settingsIntent);
                synchronized (lock) {
                    state = "permission_required";
                    message = "Allow Leaf to install updates in Android settings, then tap Install update again.";
                    return buildStatusLocked();
                }
            } catch (RuntimeException ex) {
                synchronized (lock) {
                    state = "error";
                    message = "Could not open Android install permission settings.";
                    return buildStatusLocked();
                }
            }
        }

        try {
            Uri contentUri = FileProvider.getUriForFile(
                    appContext,
                    appContext.getPackageName() + ".fileprovider",
                    apkFile);
            Intent installIntent = new Intent(Intent.ACTION_VIEW);
            installIntent.setDataAndType(contentUri, APK_MIME);
            installIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(installIntent);
            synchronized (lock) {
                state = "installing";
                message = "Confirm the Android update prompt to finish installing.";
                return buildStatusLocked();
            }
        } catch (RuntimeException ex) {
            synchronized (lock) {
                state = "error";
                message = "Could not launch the Android installer.";
                return buildStatusLocked();
            }
        }
    }

    public void onResume() {
        synchronized (lock) {
            if (destroyed) {
                return;
            }
            if ("permission_required".equals(state) && appContext.getPackageManager().canRequestPackageInstalls()) {
                state = "ready";
                message = null;
            } else if ("installing".equals(state)) {
                // User returned without completing the system prompt; keep the verified APK ready.
                File apkFile = pendingApkFile();
                if (apkFile.isFile() && expectedSha256 != null) {
                    state = "ready";
                    message = null;
                }
            }
        }
    }

    public void destroy() {
        synchronized (lock) {
            destroyed = true;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void runCheckAndDownload() {
        try {
            byte[] jsonBytes = fetchBoundedHttps(
                    AndroidUpdatePolicy.RELEASES_API_URL,
                    true,
                    AndroidUpdatePolicy.MAX_API_JSON_BYTES);
            List<AndroidUpdatePolicy.ReleaseCandidate> candidates = parseReleasesJson(
                    new String(jsonBytes, StandardCharsets.UTF_8));
            AndroidUpdatePolicy.SelectedUpdate selected = AndroidUpdatePolicy.selectLatestUpdate(
                    candidates, BuildConfig.VERSION_NAME);
            if (selected == null) {
                synchronized (lock) {
                    clearPendingApkLocked();
                    latestVersion = null;
                    releaseNotes = null;
                    expectedSha256 = null;
                    downloadedBytes = 0L;
                    totalBytes = 0L;
                    state = "current";
                    message = null;
                }
                return;
            }

            String resolvedSha = selected.expectedSha256();
            if (resolvedSha == null && selected.checksumUrl() != null) {
                byte[] sumsBytes = fetchBoundedHttps(
                        selected.checksumUrl(),
                        false,
                        AndroidUpdatePolicy.MAX_CHECKSUM_BYTES);
                resolvedSha = AndroidUpdatePolicy.parseSha256Sums(
                        new String(sumsBytes, StandardCharsets.UTF_8),
                        selected.apkName());
            }
            if (resolvedSha == null) {
                failUpdate("The update checksum could not be verified.");
                return;
            }

            File pendingFile = pendingApkFile();
            if (pendingFile.isFile() && verifyDownloadedApk(pendingFile, resolvedSha)) {
                synchronized (lock) {
                    latestVersion = selected.version();
                    releaseNotes = selected.summary();
                    expectedSha256 = resolvedSha;
                    downloadedBytes = pendingFile.length();
                    totalBytes = pendingFile.length();
                    state = "ready";
                    message = null;
                }
                return;
            }

            synchronized (lock) {
                if (destroyed) {
                    return;
                }
                latestVersion = selected.version();
                releaseNotes = selected.summary();
                expectedSha256 = resolvedSha;
                downloadedBytes = 0L;
                totalBytes = selected.apkSizeBytes();
                state = "downloading";
                message = null;
            }

            File updatesDir = updatesDir();
            if (!updatesDir.isDirectory() && !updatesDir.mkdirs()) {
                failUpdate(FAILURE_MESSAGE);
                return;
            }
            File tempFile = new File(updatesDir, TEMP_APK_NAME);
            if (tempFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
            }

            String actualSha = downloadApkWithSha256(selected.apkUrl(), tempFile);
            if (!resolvedSha.equals(actualSha) || !verifyDownloadedApk(tempFile, resolvedSha)) {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
                failUpdate("The downloaded update failed verification.");
                return;
            }

            if (pendingFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                pendingFile.delete();
            }
            if (!tempFile.renameTo(pendingFile)) {
                //noinspection ResultOfMethodCallIgnored
                tempFile.delete();
                failUpdate(FAILURE_MESSAGE);
                return;
            }

            synchronized (lock) {
                if (destroyed) {
                    return;
                }
                downloadedBytes = pendingFile.length();
                totalBytes = pendingFile.length();
                state = "ready";
                message = null;
            }
        } catch (IOException | JSONException | IllegalArgumentException | NoSuchAlgorithmException ex) {
            failUpdate(FAILURE_MESSAGE);
        } catch (RuntimeException ex) {
            failUpdate(FAILURE_MESSAGE);
        }
    }

    private void failUpdate(String safeMessage) {
        synchronized (lock) {
            if (destroyed) {
                return;
            }
            state = "error";
            message = safeMessage;
        }
    }

    private JSObject buildStatusLocked() {
        JSObject out = new JSObject();
        out.put("version", BuildConfig.VERSION_NAME);
        out.put("state", state);
        if (latestVersion != null) {
            out.put("latestVersion", latestVersion);
        }
        if (releaseNotes != null) {
            out.put("releaseNotes", releaseNotes);
        }
        if ("downloading".equals(state)) {
            out.put("downloadedBytes", downloadedBytes);
            out.put("totalBytes", totalBytes);
        }
        if (message != null) {
            out.put("message", message);
        }
        return out;
    }

    private File updatesDir() {
        return new File(appContext.getCacheDir(), UPDATES_DIR_NAME);
    }

    private File pendingApkFile() {
        return new File(updatesDir(), PENDING_APK_NAME);
    }

    private void clearPendingApkLocked() {
        File dir = updatesDir();
        File pending = new File(dir, PENDING_APK_NAME);
        File temp = new File(dir, TEMP_APK_NAME);
        if (pending.exists()) {
            //noinspection ResultOfMethodCallIgnored
            pending.delete();
        }
        if (temp.exists()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
    }

    private void cleanupStaleUpdates() {
        File dir = updatesDir();
        if (!dir.isDirectory()) {
            return;
        }
        File temp = new File(dir, TEMP_APK_NAME);
        if (temp.exists()) {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
        File pending = new File(dir, PENDING_APK_NAME);
        if (pending.isFile()) {
            PackageInfo archiveInfo = readArchivePackageInfo(pending);
            if (archiveInfo == null
                    || !appContext.getPackageName().equals(archiveInfo.packageName)
                    || archiveInfo.getLongVersionCode() <= BuildConfig.VERSION_CODE) {
                //noinspection ResultOfMethodCallIgnored
                pending.delete();
            }
        }
    }

    private HttpsURLConnection openPinnedConnection(String rawUrl, boolean isApi) throws IOException {
        URI current = isApi
                ? AndroidUpdatePolicy.validateApiUri(rawUrl)
                : AndroidUpdatePolicy.validateDownloadUri(rawUrl);

        for (int hops = 0; hops <= AndroidUpdatePolicy.MAX_REDIRECTS; hops++) {
            URL url = current.toURL();
            HttpURLConnection raw = (HttpURLConnection) url.openConnection();
            if (!(raw instanceof HttpsURLConnection)) {
                throw new IOException("Only HTTPS connections are allowed.");
            }
            HttpsURLConnection conn = (HttpsURLConnection) raw;
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", "LeafAndroid/" + BuildConfig.VERSION_NAME);
            if (isApi) {
                conn.setRequestProperty("Accept", "application/vnd.github+json");
            }
            conn.connect();

            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) {
                return conn;
            }
            if (!isApi && (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308)) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null || location.trim().isEmpty()) {
                    throw new IOException("Redirect target missing.");
                }
                current = AndroidUpdatePolicy.validateDownloadUri(current.resolve(location.trim()).toString());
                continue;
            }
            conn.disconnect();
            throw new IOException("Unexpected HTTP status: " + code);
        }
        throw new IOException("Too many redirects.");
    }

    private byte[] fetchBoundedHttps(String rawUrl, boolean isApi, int maxBytes) throws IOException {
        HttpsURLConnection conn = openPinnedConnection(rawUrl, isApi);
        InputStream in = null;
        try {
            long declared = conn.getContentLengthLong();
            if (declared > (long) maxBytes) {
                throw new IOException("Response exceeds size limit.");
            }
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(
                    declared > 0L ? (int) Math.min(declared, (long) maxBytes) : 16 * 1024);
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("Response exceeds size limit.");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            closeQuietly(in);
            conn.disconnect();
        }
    }

    private String downloadApkWithSha256(String apkUrl, File destFile)
            throws IOException, NoSuchAlgorithmException {
        HttpsURLConnection conn = openPinnedConnection(apkUrl, false);
        InputStream in = null;
        BufferedOutputStream out = null;
        try {
            long declared = conn.getContentLengthLong();
            if (declared > AndroidUpdatePolicy.MAX_APK_BYTES) {
                throw new IOException("APK exceeds size limit.");
            }
            if (declared > 0L) {
                synchronized (lock) {
                    totalBytes = declared;
                }
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            in = new DigestInputStream(conn.getInputStream(), md);
            out = new BufferedOutputStream(new FileOutputStream(destFile), 16 * 1024);
            byte[] buffer = new byte[16 * 1024];
            long total = 0L;
            long lastReported = 0L;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > AndroidUpdatePolicy.MAX_APK_BYTES) {
                    throw new IOException("APK exceeds size limit.");
                }
                out.write(buffer, 0, read);
                if (total - lastReported >= 64 * 1024) {
                    lastReported = total;
                    synchronized (lock) {
                        downloadedBytes = total;
                    }
                }
            }
            out.flush();
            if (declared > 0L && total != declared) {
                throw new IOException("Truncated APK download.");
            }
            synchronized (lock) {
                downloadedBytes = total;
            }
            return toHexLower(md.digest());
        } finally {
            closeQuietly(out);
            closeQuietly(in);
            conn.disconnect();
        }
    }

    private boolean verifyDownloadedApk(File apkFile, String expectedHex) {
        if (!apkFile.isFile() || apkFile.length() <= 0L || apkFile.length() > AndroidUpdatePolicy.MAX_APK_BYTES) {
            return false;
        }
        String actualSha = computeFileSha256(apkFile);
        if (actualSha == null || !expectedHex.equals(actualSha)) {
            return false;
        }
        PackageInfo archiveInfo = readArchivePackageInfo(apkFile);
        if (archiveInfo == null) {
            return false;
        }
        if (!appContext.getPackageName().equals(archiveInfo.packageName)) {
            return false;
        }
        if (archiveInfo.getLongVersionCode() <= BuildConfig.VERSION_CODE) {
            return false;
        }
        List<String> installedSigners = readInstalledSignerDigests();
        List<String> archiveSigners = extractSignerDigests(archiveInfo);
        return AndroidUpdatePolicy.hasMatchingSigner(installedSigners, archiveSigners);
    }

    private PackageInfo readArchivePackageInfo(File apkFile) {
        try {
            return appContext.getPackageManager().getPackageArchiveInfo(
                    apkFile.getAbsolutePath(),
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private List<String> readInstalledSignerDigests() {
        try {
            PackageInfo info = appContext.getPackageManager().getPackageInfo(
                    appContext.getPackageName(),
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES));
            return extractSignerDigests(info);
        } catch (PackageManager.NameNotFoundException | RuntimeException ex) {
            return new ArrayList<String>();
        }
    }

    private static List<String> extractSignerDigests(PackageInfo info) {
        List<String> digests = new ArrayList<String>();
        if (info == null || info.signingInfo == null) {
            return digests;
        }
        SigningInfo signingInfo = info.signingInfo;
        Signature[] signatures = signingInfo.hasMultipleSigners()
                ? signingInfo.getApkContentsSigners()
                : signingInfo.getSigningCertificateHistory();
        if (signatures == null) {
            return digests;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature sig : signatures) {
                if (sig != null) {
                    md.reset();
                    digests.add(toHexLower(md.digest(sig.toByteArray())));
                }
            }
        } catch (NoSuchAlgorithmException ex) {
            return new ArrayList<String>();
        }
        return digests;
    }

    private static String computeFileSha256(File file) {
        InputStream in = null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            in = new FileInputStream(file);
            byte[] buffer = new byte[16 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                md.update(buffer, 0, read);
            }
            return toHexLower(md.digest());
        } catch (IOException | NoSuchAlgorithmException ex) {
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private static List<AndroidUpdatePolicy.ReleaseCandidate> parseReleasesJson(String json)
            throws JSONException {
        JSONArray array = new JSONArray(json);
        List<AndroidUpdatePolicy.ReleaseCandidate> out = new ArrayList<AndroidUpdatePolicy.ReleaseCandidate>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            String tagName = obj.optString("tag_name", "");
            boolean draft = obj.optBoolean("draft", false);
            String body = obj.optString("body", "");
            JSONArray rawAssets = obj.optJSONArray("assets");
            List<AndroidUpdatePolicy.ReleaseAsset> assets = new ArrayList<AndroidUpdatePolicy.ReleaseAsset>();
            if (rawAssets != null) {
                for (int j = 0; j < rawAssets.length(); j++) {
                    JSONObject asset = rawAssets.optJSONObject(j);
                    if (asset == null) {
                        continue;
                    }
                    String name = asset.optString("name", "");
                    String downloadUrl = asset.optString("browser_download_url", "");
                    long size = asset.optLong("size", 0L);
                    String digest = asset.isNull("digest") ? null : asset.optString("digest", null);
                    assets.add(new AndroidUpdatePolicy.ReleaseAsset(name, downloadUrl, size, digest));
                }
            }
            out.add(new AndroidUpdatePolicy.ReleaseCandidate(tagName, draft, body, assets));
        }
        return out;
    }

    private static String toHexLower(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        final char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            chars[i * 2] = hex[v >>> 4];
            chars[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(chars);
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }
}
