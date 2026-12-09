package org.leafreader.android.core.model;

import java.util.Objects;

/**
 * Immutable application settings record.
 */
public final class AppSettingsRecord {

    public static final String MODE_CONTINUOUS = "continuous";
    public static final String MODE_PAGINATED = "paginated";
    public static final String LAYOUT_SINGLE = "single";
    public static final String LAYOUT_DOUBLE = "double";

    private final String mode;
    private final String pageLayout;
    private final String appearanceJson;
    private final long updatedAtEpochMs;

    public AppSettingsRecord(String mode, String pageLayout, String appearanceJson, long updatedAtEpochMs) {
        this.mode = requireMode(mode);
        this.pageLayout = requirePageLayout(pageLayout);
        this.appearanceJson = normalizeNullable(appearanceJson);
        if (updatedAtEpochMs < 0L) {
            throw new IllegalArgumentException("updatedAtEpochMs must be >= 0");
        }
        this.updatedAtEpochMs = updatedAtEpochMs;
    }

    public static AppSettingsRecord defaults(long nowMs) {
        return new AppSettingsRecord(MODE_CONTINUOUS, LAYOUT_SINGLE, null, nowMs);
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

    @Override
    public String toString() {
        return "AppSettingsRecord{mode=" + mode
                + ", pageLayout=" + pageLayout
                + ", appearanceJson=" + (appearanceJson == null ? "null" : "<present>")
                + ", updatedAtEpochMs=" + updatedAtEpochMs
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

    private static String normalizeNullable(String value) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException("appearanceJson must be null or non-blank");
        }
        return value;
    }
}
