package org.leafreader.android.core.fonts;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class FontCatalog {
    private final List<FontCatalogEntry> entries;

    private FontCatalog(List<FontCatalogEntry> source) {
        List<FontCatalogEntry> list = new ArrayList<FontCatalogEntry>(source);
        validate(list);
        this.entries = Collections.unmodifiableList(list);
    }

    private static void validate(List<FontCatalogEntry> list) {
        Set<String> ids = new HashSet<String>();
        Set<String> families = new HashSet<String>();
        for (FontCatalogEntry entry : list) {
            Objects.requireNonNull(entry, "entry");
            if (!ids.add(entry.fontId())) {
                throw new IllegalArgumentException("Duplicate fontId: " + entry.fontId());
            }
            if (!families.add(entry.familyName())) {
                throw new IllegalArgumentException("Duplicate familyName: " + entry.familyName());
            }
        }
    }

    public static FontCatalog create() {
        List<FontCatalogEntry> list = new ArrayList<FontCatalogEntry>();
        list.add(new FontCatalogEntry(
                "liberation-sans",
                "Liberation Sans Reader",
                "Liberation Sans",
                "bundled",
                null,
                "f8ace1f892b2bd9dc1792ba7f097fa7588f84fed48321480e04de5390828221f",
                true,
                "fonts/LiberationSans-Regular.ttf",
                new FontLicenseInfo(
                        "SIL Open Font License 1.1",
                        "https://github.com/liberationfonts/liberation-fonts/blob/main/LICENSE",
                        "Digitized data copyright (c) 2010 Google Corporation; Copyright (c) 2012 Red Hat, Inc. Reserved Font Name: Liberation.",
                        "fonts/OFL-Liberation.txt")));
        list.add(new FontCatalogEntry(
                "atkinson-hyperlegible",
                "Atkinson Hyperlegible Reader",
                "Atkinson Hyperlegible",
                "google/fonts@1b22086d13bdbbf5ec63d01a39a49246e4ac355f",
                "https://raw.githubusercontent.com/google/fonts/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/AtkinsonHyperlegible-Regular.ttf",
                "7fb917c89019896d0b52ee84b7cbb3304c18cb90b19a62f5e32712bd23e97669",
                false,
                null,
                new FontLicenseInfo(
                        "SIL Open Font License 1.1",
                        "https://github.com/google/fonts/blob/1b22086d13bdbbf5ec63d01a39a49246e4ac355f/ofl/atkinsonhyperlegible/OFL.txt",
                        "Copyright 2020 Braille Institute of America, Inc.",
                        null)));
        list.add(new FontCatalogEntry(
                "source-serif-4",
                "Source Serif 4 Reader",
                "Source Serif 4",
                "google/fonts@7b203a635ebe80801c80f29633d4fc467cd1214e",
                "https://raw.githubusercontent.com/google/fonts/7b203a635ebe80801c80f29633d4fc467cd1214e/ofl/sourceserif4/SourceSerif4%5Bopsz,wght%5D.ttf",
                "97b2d4da6e3cb494b5a1e66ae176914d852ccabef49e0c02c0df25f3e39aca0b",
                false,
                null,
                new FontLicenseInfo(
                        "SIL Open Font License 1.1",
                        "https://github.com/adobe-fonts/source-serif/blob/release/LICENSE.md",
                        "Copyright 2014-2021 Adobe Systems Incorporated. Reserved Font Name: Source.",
                        null)));
        return new FontCatalog(list);
    }

    public static FontCatalog of(List<FontCatalogEntry> entries) {
        Objects.requireNonNull(entries, "entries");
        return new FontCatalog(entries);
    }

    public List<FontCatalogEntry> entries() {
        return entries;
    }

    public FontCatalogEntry getById(String fontId) {
        if (fontId == null) {
            return null;
        }
        for (FontCatalogEntry entry : entries) {
            if (entry.fontId().equals(fontId)) {
                return entry;
            }
        }
        return null;
    }
}
