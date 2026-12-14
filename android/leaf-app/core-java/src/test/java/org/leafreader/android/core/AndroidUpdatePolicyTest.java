package org.leafreader.android.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.leafreader.android.core.updates.AndroidUpdatePolicy;

public final class AndroidUpdatePolicyTest {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        testVersionComparison();
        testHostAllowlist();
        testSha256Parsing();
        testSelectLatestAndroidRelease();
        testSignerMatching();
        testReleaseNotesSummary();
        System.out.println("AndroidUpdatePolicyTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void check(String name, boolean condition) {
        if (condition) {
            passed++;
            System.out.println("PASS: " + name);
        } else {
            failed++;
            System.err.println("FAIL: " + name);
        }
    }

    private static boolean throwsIllegalArg(Runnable runnable) {
        try {
            runnable.run();
            return false;
        } catch (IllegalArgumentException ex) {
            return true;
        }
    }

    private static void testVersionComparison() {
        check("extract android tag", "0.1.3-alpha".equals(AndroidUpdatePolicy.extractVersionFromTag("android-v0.1.3-alpha")));
        check("ignore desktop tag", AndroidUpdatePolicy.extractVersionFromTag("v0.3.5") == null);
        check("ignore malformed tag", AndroidUpdatePolicy.extractVersionFromTag("android-vnext") == null);

        check("patch alpha bump", AndroidUpdatePolicy.compareVersions("0.1.3-alpha", "0.1.2-alpha") > 0);
        check("equal versions", AndroidUpdatePolicy.compareVersions("0.1.3-alpha", "0.1.3-alpha") == 0);
        check("downgrade rejected", AndroidUpdatePolicy.compareVersions("0.1.1-alpha", "0.1.2-alpha") < 0);
        check("stable beats prerelease", AndroidUpdatePolicy.compareVersions("0.1.3", "0.1.3-alpha") > 0);
        check("beta beats alpha", AndroidUpdatePolicy.compareVersions("0.1.3-beta", "0.1.3-alpha") > 0);
        check("numeric prerelease ordering", AndroidUpdatePolicy.compareVersions("0.1.3-alpha.10", "0.1.3-alpha.2") > 0);
    }

    private static void testHostAllowlist() {
        check("api allowlisted", AndroidUpdatePolicy.validateApiUri(AndroidUpdatePolicy.RELEASES_API_URL) != null);
        check("api rejects non-api host", throwsIllegalArg(() -> AndroidUpdatePolicy.validateApiUri("https://github.com/repos")));
        check("download allows github.com", AndroidUpdatePolicy.validateDownloadUri("https://github.com/saad-m2/folio-epub-reader/releases/download/android-v0.1.3-alpha/Leaf-Android-0.1.3-alpha.apk") != null);
        check("download allows objects.githubusercontent.com", AndroidUpdatePolicy.validateDownloadUri("https://objects.githubusercontent.com/github-production-release-asset/123") != null);
        check("download allows release-assets.githubusercontent.com", AndroidUpdatePolicy.validateDownloadUri("https://release-assets.githubusercontent.com/github-production-release-asset/123") != null);
        check("download rejects http", throwsIllegalArg(() -> AndroidUpdatePolicy.validateDownloadUri("http://github.com/a.apk")));
        check("download rejects evil host", throwsIllegalArg(() -> AndroidUpdatePolicy.validateDownloadUri("https://evil.example/a.apk")));
        check("download rejects userinfo", throwsIllegalArg(() -> AndroidUpdatePolicy.validateDownloadUri("https://user@github.com/a.apk")));
        check("download rejects custom port", throwsIllegalArg(() -> AndroidUpdatePolicy.validateDownloadUri("https://github.com:8443/a.apk")));
    }

    private static void testSha256Parsing() {
        String hex = "88f4985ddebb5d443576bee36b45856cd176e598e12e3770f5195ab6a3af7cda";
        check("normalize prefixed digest", hex.equals(AndroidUpdatePolicy.normalizeSha256("sha256:" + hex.toUpperCase())));
        check("reject short digest", AndroidUpdatePolicy.normalizeSha256("sha256:abcd") == null);
        String sums = hex + "  Leaf-Android-0.1.3-alpha.apk\n"
                + "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa *Other.apk\n";
        check("parse SHA256SUMS.txt", hex.equals(AndroidUpdatePolicy.parseSha256Sums(sums, "Leaf-Android-0.1.3-alpha.apk")));
        check("parse missing asset returns null", AndroidUpdatePolicy.parseSha256Sums(sums, "Missing.apk") == null);
    }

    private static void testSelectLatestAndroidRelease() {
        String sha3 = "1111111111111111111111111111111111111111111111111111111111111111";
        String sha4 = "2222222222222222222222222222222222222222222222222222222222222222";
        List<AndroidUpdatePolicy.ReleaseCandidate> candidates = Arrays.asList(
                new AndroidUpdatePolicy.ReleaseCandidate(
                        "v0.9.0",
                        false,
                        "Windows release",
                        Collections.singletonList(new AndroidUpdatePolicy.ReleaseAsset(
                                "WindowsEpubReaderSetup.exe", "https://github.com/a/b/setup.exe", 50_000_000L, "sha256:" + sha4))),
                new AndroidUpdatePolicy.ReleaseCandidate(
                        "android-v0.1.5-alpha",
                        true,
                        "Draft release must be ignored",
                        Collections.singletonList(new AndroidUpdatePolicy.ReleaseAsset(
                                "Leaf-Android-0.1.5-alpha.apk", "https://github.com/a/b/Leaf-Android-0.1.5-alpha.apk", 9_000_000L, "sha256:" + sha4))),
                new AndroidUpdatePolicy.ReleaseCandidate(
                        "android-v0.1.4-alpha",
                        false,
                        "Unverified release without digest or SHA256SUMS must be ignored",
                        Collections.singletonList(new AndroidUpdatePolicy.ReleaseAsset(
                                "Leaf-Android-0.1.4-alpha.apk", "https://github.com/a/b/Leaf-Android-0.1.4-alpha.apk", 9_000_000L, null))),
                new AndroidUpdatePolicy.ReleaseCandidate(
                        "android-v0.1.3-alpha",
                        false,
                        "New Android UI and in-app updater.",
                        Arrays.asList(
                                new AndroidUpdatePolicy.ReleaseAsset(
                                        "Leaf-Android-0.1.3-alpha.apk",
                                        "https://github.com/saad-m2/folio-epub-reader/releases/download/android-v0.1.3-alpha/Leaf-Android-0.1.3-alpha.apk",
                                        9_000_000L,
                                        "sha256:" + sha3),
                                new AndroidUpdatePolicy.ReleaseAsset(
                                        "SHA256SUMS.txt",
                                        "https://github.com/saad-m2/folio-epub-reader/releases/download/android-v0.1.3-alpha/SHA256SUMS.txt",
                                        96L,
                                        null))),
                new AndroidUpdatePolicy.ReleaseCandidate(
                        "android-v0.1.2-alpha",
                        false,
                        "Current",
                        Collections.singletonList(new AndroidUpdatePolicy.ReleaseAsset(
                                "Leaf-Android-0.1.2-alpha.apk",
                                "https://github.com/saad-m2/folio-epub-reader/releases/download/android-v0.1.2-alpha/Leaf-Android-0.1.2-alpha.apk",
                                8_600_000L,
                                "sha256:" + sha3))));

        AndroidUpdatePolicy.SelectedUpdate selected = AndroidUpdatePolicy.selectLatestUpdate(candidates, "0.1.2-alpha");
        check("selects newest verified non-draft android release", selected != null && "0.1.3-alpha".equals(selected.version()));
        check("keeps expected sha256", selected != null && sha3.equals(selected.expectedSha256()));
        check("returns null when already current", AndroidUpdatePolicy.selectLatestUpdate(candidates, "0.1.3-alpha") == null);
    }

    private static void testSignerMatching() {
        String certA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String certB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        check("same signer matches", AndroidUpdatePolicy.hasMatchingSigner(Collections.singletonList(certA), Collections.singletonList(certA.toUpperCase())));
        check("different signer rejected", !AndroidUpdatePolicy.hasMatchingSigner(Collections.singletonList(certA), Collections.singletonList(certB)));
        check("empty signer rejected", !AndroidUpdatePolicy.hasMatchingSigner(Collections.<String>emptyList(), Collections.singletonList(certA)));
    }

    private static void testReleaseNotesSummary() {
        String summary = AndroidUpdatePolicy.summarizeReleaseNotes("# Title\n- **Merged** Home screen https://example.com\n- Clean reader");
        check("summary strips markdown and urls", summary != null && summary.contains("Merged Home screen") && !summary.contains("https://") && !summary.contains("**"));
    }
}
