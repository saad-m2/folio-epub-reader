package org.leafreader.android.core.updates;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AndroidUpdatePolicy {

    public static final String REPOSITORY = "saad-m2/folio-epub-reader";
    public static final String RELEASES_API_URL =
            "https://api.github.com/repos/" + REPOSITORY + "/releases?per_page=15";
    public static final String ANDROID_TAG_PREFIX = "android-v";
    public static final long MAX_APK_BYTES = 128L * 1024L * 1024L;
    public static final int MAX_API_JSON_BYTES = 2 * 1024 * 1024;
    public static final int MAX_CHECKSUM_BYTES = 64 * 1024;
    public static final int MAX_REDIRECTS = 5;
    public static final int MAX_SUMMARY_LENGTH = 280;

    private static final Set<String> ALLOWED_API_HOSTS = Collections.singleton("api.github.com");
    private static final Set<String> ALLOWED_DOWNLOAD_HOSTS;
    static {
        Set<String> hosts = new HashSet<String>();
        hosts.add("github.com");
        hosts.add("objects.githubusercontent.com");
        hosts.add("release-assets.githubusercontent.com");
        hosts.add("github-releases.githubusercontent.com");
        ALLOWED_DOWNLOAD_HOSTS = Collections.unmodifiableSet(hosts);
    }

    private static final Pattern SEMVER_PATTERN = Pattern.compile(
            "^(\\d{1,5})\\.(\\d{1,5})\\.(\\d{1,5})(?:-([A-Za-z0-9.-]{1,64}))?$");
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final Pattern APK_ASSET_NAME_PATTERN = Pattern.compile(
            "^Leaf-Android-[A-Za-z0-9._-]{1,64}\\.apk$");
    private static final Pattern SHA256SUMS_LINE_PATTERN = Pattern.compile(
            "^([0-9a-fA-F]{64})\\s+\\*?([^\\r\\n]+)$");

    private AndroidUpdatePolicy() {}

    public static final class ReleaseAsset {
        private final String name;
        private final String downloadUrl;
        private final long sizeBytes;
        private final String sha256Digest;

        public ReleaseAsset(String name, String downloadUrl, long sizeBytes, String sha256Digest) {
            this.name = name == null ? "" : name;
            this.downloadUrl = downloadUrl == null ? "" : downloadUrl;
            this.sizeBytes = sizeBytes;
            this.sha256Digest = sha256Digest;
        }

        public String name() {
            return name;
        }

        public String downloadUrl() {
            return downloadUrl;
        }

        public long sizeBytes() {
            return sizeBytes;
        }

        public String sha256Digest() {
            return sha256Digest;
        }
    }

    public static final class ReleaseCandidate {
        private final String tagName;
        private final boolean draft;
        private final String body;
        private final List<ReleaseAsset> assets;

        public ReleaseCandidate(String tagName, boolean draft, String body, List<ReleaseAsset> assets) {
            this.tagName = tagName == null ? "" : tagName;
            this.draft = draft;
            this.body = body == null ? "" : body;
            this.assets = assets == null
                    ? Collections.<ReleaseAsset>emptyList()
                    : Collections.unmodifiableList(new ArrayList<ReleaseAsset>(assets));
        }

        public String tagName() {
            return tagName;
        }

        public boolean draft() {
            return draft;
        }

        public String body() {
            return body;
        }

        public List<ReleaseAsset> assets() {
            return assets;
        }
    }

    public static final class SelectedUpdate {
        private final String tagName;
        private final String version;
        private final String apkName;
        private final String apkUrl;
        private final long apkSizeBytes;
        private final String expectedSha256;
        private final String checksumUrl;
        private final String summary;

        public SelectedUpdate(
                String tagName,
                String version,
                String apkName,
                String apkUrl,
                long apkSizeBytes,
                String expectedSha256,
                String checksumUrl,
                String summary) {
            this.tagName = tagName;
            this.version = version;
            this.apkName = apkName;
            this.apkUrl = apkUrl;
            this.apkSizeBytes = apkSizeBytes;
            this.expectedSha256 = expectedSha256;
            this.checksumUrl = checksumUrl;
            this.summary = summary;
        }

        public String tagName() {
            return tagName;
        }

        public String version() {
            return version;
        }

        public String apkName() {
            return apkName;
        }

        public String apkUrl() {
            return apkUrl;
        }

        public long apkSizeBytes() {
            return apkSizeBytes;
        }

        public String expectedSha256() {
            return expectedSha256;
        }

        public String checksumUrl() {
            return checksumUrl;
        }

        public String summary() {
            return summary;
        }
    }

    public static URI validateApiUri(String rawUrl) {
        return validateAllowedHttpsUri(rawUrl, ALLOWED_API_HOSTS);
    }

    public static URI validateDownloadUri(String rawUrl) {
        return validateAllowedHttpsUri(rawUrl, ALLOWED_DOWNLOAD_HOSTS);
    }

    private static URI validateAllowedHttpsUri(String rawUrl, Set<String> allowedHosts) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("Update URL is empty.");
        }
        final URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Update URL is malformed.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("Update URL must use HTTPS.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Update URL must not contain user info.");
        }
        if (uri.getPort() != -1 && uri.getPort() != 443) {
            throw new IllegalArgumentException("Update URL must use standard HTTPS port.");
        }
        String host = uri.getHost();
        if (host == null || !allowedHosts.contains(host.toLowerCase(Locale.US))) {
            throw new IllegalArgumentException("Update URL host is not allowlisted.");
        }
        if (uri.getRawPath() == null || uri.getRawPath().isEmpty()) {
            throw new IllegalArgumentException("Update URL path is missing.");
        }
        return uri;
    }

    public static String extractVersionFromTag(String tagName) {
        if (tagName == null || !tagName.startsWith(ANDROID_TAG_PREFIX)) {
            return null;
        }
        String version = tagName.substring(ANDROID_TAG_PREFIX.length());
        return SEMVER_PATTERN.matcher(version).matches() ? version : null;
    }

    public static boolean isValidVersion(String version) {
        return version != null && SEMVER_PATTERN.matcher(version.trim()).matches();
    }

    public static int compareVersions(String candidate, String current) {
        Matcher m1 = candidate == null ? null : SEMVER_PATTERN.matcher(candidate.trim());
        Matcher m2 = current == null ? null : SEMVER_PATTERN.matcher(current.trim());
        if (m1 == null || !m1.matches() || m2 == null || !m2.matches()) {
            throw new IllegalArgumentException("Invalid semantic version.");
        }
        for (int i = 1; i <= 3; i++) {
            int a = Integer.parseInt(m1.group(i));
            int b = Integer.parseInt(m2.group(i));
            if (a != b) {
                return Integer.compare(a, b);
            }
        }
        String pre1 = m1.group(4);
        String pre2 = m2.group(4);
        if (pre1 == null && pre2 == null) {
            return 0;
        }
        if (pre1 == null) {
            return 1; // Stable release is newer than prerelease of same major.minor.patch.
        }
        if (pre2 == null) {
            return -1;
        }
        String[] parts1 = pre1.split("\\.");
        String[] parts2 = pre2.split("\\.");
        int len = Math.max(parts1.length, parts2.length);
        for (int i = 0; i < len; i++) {
            if (i >= parts1.length) {
                return -1;
            }
            if (i >= parts2.length) {
                return 1;
            }
            String p1 = parts1[i];
            String p2 = parts2[i];
            boolean n1 = isDigits(p1);
            boolean n2 = isDigits(p2);
            int cmp;
            if (n1 && n2) {
                cmp = Integer.compare(Integer.parseInt(p1), Integer.parseInt(p2));
            } else if (n1) {
                cmp = -1;
            } else if (n2) {
                cmp = 1;
            } else {
                cmp = p1.compareToIgnoreCase(p2);
            }
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static boolean isDigits(String value) {
        if (value == null || value.isEmpty() || value.length() > 9) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    public static String normalizeSha256(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.regionMatches(true, 0, "sha256:", 0, 7)) {
            trimmed = trimmed.substring(7).trim();
        }
        if (!SHA256_HEX_PATTERN.matcher(trimmed).matches()) {
            return null;
        }
        return trimmed.toLowerCase(Locale.US);
    }

    public static String parseSha256Sums(String sumsText, String assetName) {
        if (sumsText == null || assetName == null || assetName.trim().isEmpty()) {
            return null;
        }
        String target = assetName.trim();
        String[] lines = sumsText.split("\\r?\\n");
        for (String line : lines) {
            Matcher matcher = SHA256SUMS_LINE_PATTERN.matcher(line.trim());
            if (!matcher.matches()) {
                continue;
            }
            String digest = matcher.group(1);
            String file = matcher.group(2).trim();
            int slash = Math.max(file.lastIndexOf('/'), file.lastIndexOf('\\'));
            String baseName = slash >= 0 ? file.substring(slash + 1) : file;
            if (target.equals(file) || target.equals(baseName)) {
                return normalizeSha256(digest);
            }
        }
        return null;
    }

    public static SelectedUpdate selectLatestUpdate(List<ReleaseCandidate> candidates, String currentVersion) {
        if (candidates == null || !isValidVersion(currentVersion)) {
            return null;
        }
        SelectedUpdate best = null;
        for (ReleaseCandidate candidate : candidates) {
            if (candidate == null || candidate.draft()) {
                continue;
            }
            String version = extractVersionFromTag(candidate.tagName());
            if (version == null) {
                continue;
            }
            if (compareVersions(version, currentVersion) <= 0) {
                continue;
            }
            if (best != null && compareVersions(version, best.version()) <= 0) {
                continue;
            }
            ReleaseAsset apkAsset = null;
            ReleaseAsset checksumAsset = null;
            for (ReleaseAsset asset : candidate.assets()) {
                if (asset == null) {
                    continue;
                }
                String name = asset.name().trim();
                if (apkAsset == null && APK_ASSET_NAME_PATTERN.matcher(name).matches()) {
                    apkAsset = asset;
                } else if (checksumAsset == null && "SHA256SUMS.txt".equals(name)) {
                    checksumAsset = asset;
                }
            }
            if (apkAsset == null) {
                continue;
            }
            if (apkAsset.sizeBytes() <= 0L || apkAsset.sizeBytes() > MAX_APK_BYTES) {
                continue;
            }
            try {
                validateDownloadUri(apkAsset.downloadUrl());
            } catch (IllegalArgumentException ex) {
                continue;
            }
            String inlineDigest = normalizeSha256(apkAsset.sha256Digest());
            String checksumUrl = null;
            if (checksumAsset != null && checksumAsset.sizeBytes() > 0L && checksumAsset.sizeBytes() <= MAX_CHECKSUM_BYTES) {
                try {
                    validateDownloadUri(checksumAsset.downloadUrl());
                    checksumUrl = checksumAsset.downloadUrl().trim();
                } catch (IllegalArgumentException ignored) {
                    checksumUrl = null;
                }
            }
            // Never accept an update without a verifiable SHA-256 source.
            if (inlineDigest == null && checksumUrl == null) {
                continue;
            }
            best = new SelectedUpdate(
                    candidate.tagName(),
                    version,
                    apkAsset.name().trim(),
                    apkAsset.downloadUrl().trim(),
                    apkAsset.sizeBytes(),
                    inlineDigest,
                    checksumUrl,
                    summarizeReleaseNotes(candidate.body()));
        }
        return best;
    }

    public static String summarizeReleaseNotes(String body) {
        if (body == null || body.trim().isEmpty()) {
            return null;
        }
        String[] lines = body.split("\\r?\\n");
        StringBuilder out = new StringBuilder();
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("- ") || line.startsWith("* ")) {
                line = line.substring(2).trim();
            }
            line = line.replaceAll("https?://\\S+", "").replaceAll("[`*_]+", "").replaceAll("\\s+", " ").trim();
            if (line.isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(line);
            if (out.length() >= MAX_SUMMARY_LENGTH) {
                break;
            }
        }
        String text = out.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        if (text.length() > MAX_SUMMARY_LENGTH) {
            return text.substring(0, MAX_SUMMARY_LENGTH - 1).trim() + "\u2026";
        }
        return text;
    }

    public static boolean hasMatchingSigner(List<String> installedCertSha256s, List<String> archiveCertSha256s) {
        if (installedCertSha256s == null || archiveCertSha256s == null
                || installedCertSha256s.isEmpty() || archiveCertSha256s.isEmpty()) {
            return false;
        }
        Set<String> installed = new HashSet<String>();
        for (String digest : installedCertSha256s) {
            String normalized = normalizeSha256(digest);
            if (normalized == null) {
                return false;
            }
            installed.add(normalized);
        }
        Set<String> archive = new HashSet<String>();
        for (String digest : archiveCertSha256s) {
            String normalized = normalizeSha256(digest);
            if (normalized == null) {
                return false;
            }
            archive.add(normalized);
        }
        return !installed.isEmpty() && installed.equals(archive);
    }
}
