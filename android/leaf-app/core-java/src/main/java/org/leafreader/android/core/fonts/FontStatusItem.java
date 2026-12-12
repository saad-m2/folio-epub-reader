package org.leafreader.android.core.fonts;

import java.util.Objects;

public final class FontStatusItem {
    private final String fontId;
    private final String familyName;
    private final String label;
    private final String sourceKind;
    private final boolean bundled;
    private final boolean installed;
    private final long installedAt;
    private final FontLicenseInfo license;

    public FontStatusItem(
            String fontId,
            String familyName,
            String label,
            String sourceKind,
            boolean bundled,
            boolean installed,
            long installedAt,
            FontLicenseInfo license) {
        this.fontId = requireNonBlank(fontId, "fontId");
        this.familyName = requireNonBlank(familyName, "familyName");
        this.label = requireNonBlank(label, "label");
        this.sourceKind = requireNonBlank(sourceKind, "sourceKind");
        this.bundled = bundled;
        this.installed = installed;
        this.installedAt = installedAt;
        this.license = Objects.requireNonNull(license, "license");
    }

    public String fontId() { return fontId; }
    public String familyName() { return familyName; }
    public String label() { return label; }
    public String sourceKind() { return sourceKind; }
    public boolean bundled() { return bundled; }
    public boolean installed() { return installed; }
    public long installedAt() { return installedAt; }
    public FontLicenseInfo license() { return license; }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}