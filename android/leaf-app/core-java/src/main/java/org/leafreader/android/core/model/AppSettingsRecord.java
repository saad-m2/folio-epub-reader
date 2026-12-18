package org.leafreader.android.core.model;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable application settings record.
 */
public final class AppSettingsRecord {

    public static final String MODE_CONTINUOUS = "continuous";
    public static final String MODE_PAGINATED = "paginated";
    public static final String LAYOUT_SINGLE = "single";
    public static final String LAYOUT_DOUBLE = "double";
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final String mode;
    private final String pageLayout;
    private final String appearanceJson;
    private final long updatedAtEpochMs;
    private final String updatedBy;
    private final String preferredFontFamily;

    public AppSettingsRecord(String mode, String pageLayout, String appearanceJson, long updatedAtEpochMs) {
        this(mode, pageLayout, appearanceJson, updatedAtEpochMs, null, null);
    }

    public AppSettingsRecord(
            String mode,
            String pageLayout,
            String appearanceJson,
            long updatedAtEpochMs,
            String updatedBy,
            String preferredFontFamily) {
        this.mode = requireMode(mode);
        this.pageLayout = requirePageLayout(pageLayout);
        this.appearanceJson = normalizeNullable(appearanceJson, "appearanceJson");
        if (updatedAtEpochMs < 0L) {
            throw new IllegalArgumentException("updatedAtEpochMs must be >= 0");
        }
        this.updatedAtEpochMs = updatedAtEpochMs;
        String normalizedUpdatedBy = normalizeNullable(updatedBy, "updatedBy");
        if (normalizedUpdatedBy != null && !UUID_PATTERN.matcher(normalizedUpdatedBy).matches()) {
            throw new IllegalArgumentException("updatedBy must be a valid UUID");
        }
        this.updatedBy = normalizedUpdatedBy;
        this.preferredFontFamily = normalizeNullable(preferredFontFamily, "preferredFontFamily");
    }

    public static AppSettingsRecord defaults(long nowMs) {
        return new AppSettingsRecord(MODE_CONTINUOUS, LAYOUT_SINGLE, null, nowMs, null, null);
    }

    public String mode() {
        return mode;
    }

    public String pageLayout() {
        return pageLayout;
    }

    public String appearanceJson() {
        return appearanceJson;
    }

    public long updatedAtEpochMs() {
        return updatedAtEpochMs;
    }

    public String updatedBy() {
        return updatedBy;
    }

    public String preferredFontFamily() {
        return preferredFontFamily;
    }

    @Override
    public String toString() {
        return "AppSettingsRecord{mode=" + mode
                + ", pageLayout=" + pageLayout
                + ", appearanceJson=" + (appearanceJson == null ? "null" : "<present>")
                + ", updatedAtEpochMs=" + updatedAtEpochMs
                + ", updatedBy=" + (updatedBy == null ? "null" : "<present>")
                + ", preferredFontFamily=" + preferredFontFamily
                + "}";
    }

    private static String requireMode(String mode) {
        Objects.requireNonNull(mode, "mode");
        if (!MODE_CONTINUOUS.equals(mode) && !MODE_PAGINATED.equals(mode)) {
            throw new IllegalArgumentException("mode must be continuous or paginated");
        }
        return mode;
    }

    private static String requirePageLayout(String layout) {
        Objects.requireNonNull(layout, "pageLayout");
        if (!LAYOUT_SINGLE.equals(layout) && !LAYOUT_DOUBLE.equals(layout)) {
            throw new IllegalArgumentException("pageLayout must be single or double");
        }
        return layout;
    }

    private static String normalizeNullable(String value, String name) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must be null or non-blank");
        }
        return value;
    }
}
