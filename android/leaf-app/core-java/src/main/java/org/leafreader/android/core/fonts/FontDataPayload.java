package org.leafreader.android.core.fonts;

import java.util.Objects;

public final class FontDataPayload {
    private final String fontId;
    private final String familyName;
    private final String mime;
    private final String data;

    public FontDataPayload(String fontId, String familyName, String mime, String data) {
        this.fontId = requireNonBlank(fontId, "fontId");
        this.familyName = requireNonBlank(familyName, "familyName");
        this.mime = requireNonBlank(mime, "mime");
        this.data = requireNonBlank(data, "data");
    }

    public String fontId() { return fontId; }
    public String familyName() { return familyName; }
    public String mime() { return mime; }
    public String data() { return data; }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}