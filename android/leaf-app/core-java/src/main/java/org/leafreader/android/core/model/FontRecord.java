package org.leafreader.android.core.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable font record.
 */
public final class FontRecord {

    public static final String SOURCE_BUNDLED = "bundled";
    public static final String SOURCE_DOWNLOADED = "downloaded";
    private static final Pattern FONT_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,100}$");
    private static final Pattern FONT_FAMILY_PATTERN = Pattern.compile("^[A-Za-z0-9 ]{1,100}$");

    private final String fontId;
    private final String familyName;
    private final String sourceKind;
    private final String fileKey;
    private final long installedAtEpochMs;

    public FontRecord(
            String fontId,
            String familyName,
            String sourceKind,
            String fileKey,
            long installedAtEpochMs) {
        this.fontId = requireFontId(fontId);
        this.familyName = requireFamilyName(familyName);
        this.sourceKind = requireSourceKind(sourceKind);
        this.fileKey = requireNonBlank(fileKey, "fileKey");
        if (installedAtEpochMs < 0L) {
            throw new IllegalArgumentException("installedAtEpochMs must be >= 0");
        }
        this.installedAtEpochMs = installedAtEpochMs;
    }

    public String fontId() {
        return fontId;
    }

    public String familyName() {
        return familyName;
    }

    public String sourceKind() {
        return sourceKind;
    }

    public String fileKey() {
        return fileKey;
    }

    public long installedAtEpochMs() {
        return installedAtEpochMs;
    }

    @Override
    public String toString() {
        return "FontRecord{fontId=" + fontId
                + ", familyName=" + familyName
                + ", sourceKind=" + sourceKind
                + ", fileKey=" + fileKey
                + ", installedAtEpochMs=" + installedAtEpochMs
                + "}";
    }

    private static String requireFontId(String value) {
        Objects.requireNonNull(value, "fontId");
        if (!FONT_ID_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("fontId must match ^[A-Za-z0-9_-]{1,100}$");
        }
        return value;
    }

    private static String requireFamilyName(String value) {
        Objects.requireNonNull(value, "familyName");
        if (!FONT_FAMILY_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("familyName must match ^[A-Za-z0-9 ]{1,100}$");
        }
        return value;
    }

    private static String requireSourceKind(String value) {
        Objects.requireNonNull(value, "sourceKind");
        if (!SOURCE_BUNDLED.equals(value) && !SOURCE_DOWNLOADED.equals(value)) {
            throw new IllegalArgumentException("sourceKind must be bundled or downloaded");
        }
        return value;
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
