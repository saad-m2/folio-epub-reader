package org.leafreader.android.core.fonts;

import java.util.Objects;

public final class FontLicenseInfo {
    private final String name;
    private final String url;
    private final String copyright;
    private final String licenseAssetName;

    public FontLicenseInfo(String name, String url, String copyright, String licenseAssetName) {
        this.name = requireNonBlank(name, "name");
        this.url = requireHttpsUrl(url);
        this.copyright = requireNonBlank(copyright, "copyright");
        this.licenseAssetName = licenseAssetName == null ? null : requireNonBlank(licenseAssetName, "licenseAssetName");
    }

    public String name() { return name; }
    public String url() { return url; }
    public String copyright() { return copyright; }
    public String licenseAssetName() { return licenseAssetName; }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static String requireHttpsUrl(String value) {
        String url = requireNonBlank(value, "url");
        if (!url.startsWith("https://")) {
            throw new IllegalArgumentException("url must use https");
        }
        return url;
    }
}