package org.leafreader.android.core.fonts;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

public final class FontCatalogEntry {
    private static final Pattern FONT_ID_PATTERN = Pattern.compile("^[a-z0-9-]+$");
    private static final Pattern FAMILY_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9 ]{1,100}$");
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[a-f0-9]{64}$");

    private final String fontId;
    private final String familyName;
    private final String label;
    private final String version;
    private final String originUrl;
    private final String sha256;
    private final boolean bundled;
    private final String bundledAssetPath;
    private final FontLicenseInfo license;

    public FontCatalogEntry(
            String fontId,
            String familyName,
            String label,
            String version,
            String originUrl,
            String sha256,
            boolean bundled,
            String bundledAssetPath,
            FontLicenseInfo license) {
        this.fontId = requirePattern(fontId, FONT_ID_PATTERN, "fontId");
        this.familyName = requirePattern(familyName, FAMILY_NAME_PATTERN, "familyName");
        this.label = requireNonBlank(label, "label");
        this.version = requireNonBlank(version, "version");
        this.originUrl = validateOriginUrl(originUrl, bundled);
        this.sha256 = requirePattern(sha256, SHA256_PATTERN, "sha256");
        this.bundled = bundled;
        this.bundledAssetPath = validateBundledAssetPath(bundledAssetPath, bundled);
        this.license = Objects.requireNonNull(license, "license");
        if (this.originUrl != null && !this.originUrl.toLowerCase(Locale.ROOT).startsWith("https:")) {
            throw new IllegalArgumentException("originUrl must use https");
        }
    }

    public String fontId() { return fontId; }
    public String familyName() { return familyName; }
    public String label() { return label; }
    public String version() { return version; }
    public String originUrl() { return originUrl; }
    public String sha256() { return sha256; }
    public boolean bundled() { return bundled; }
    public String bundledAssetPath() { return bundledAssetPath; }
    public FontLicenseInfo license() { return license; }

    private static String validateOriginUrl(String originUrl, boolean bundled) {
        if (originUrl == null) {
            if (!bundled) {
                throw new IllegalArgumentException("originUrl is required for downloadable fonts");
            }
            return null;
        }
        String value = requireNonBlank(originUrl, "originUrl");
        final URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("originUrl is invalid", e);
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("originUrl must use https");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("originUrl must not include userinfo");
        }
        if (uri.getRawFragment() != null) {
            throw new IllegalArgumentException("originUrl must not include fragment");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("originUrl host is required");
        }
        return value;
    }

    private static String validateBundledAssetPath(String bundledAssetPath, boolean bundled) {
        if (bundled) {
            return requireNonBlank(bundledAssetPath, "bundledAssetPath");
        }
        if (bundledAssetPath != null) {
            throw new IllegalArgumentException("bundledAssetPath must be null for downloadable fonts");
        }
        return null;
    }

    private static String requirePattern(String value, Pattern pattern, String name) {
        String text = requireNonBlank(value, name);
        if (!pattern.matcher(text).matches()) {
            throw new IllegalArgumentException(name + " is invalid");
        }
        return text;
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}