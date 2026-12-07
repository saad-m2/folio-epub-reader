package org.leafreader.spike.saf.core;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Shared fixture identity constants and strict synthetic URI validation for the
 * A02 SAF feasibility probe.
 *
 * <p>Only the exact synthetic provider authority and the three fixed UTF-8 toy
 * document IDs are accepted. Real provider authorities and arbitrary URIs are
 * rejected before any grant or read attempt.
 */
public final class SafFixtureIdentity {

    public static final String AUTHORITY = "org.leafreader.spike.saf";

    public static final String ROOT_ID = "saf-probe-root";

    public static final String ROOT_DOCUMENT_ID = "saf-probe-root-dir";

    public static final String DOC_ID_SMALL = "saf-probe-toy-small";

    public static final String DOC_ID_EXACT = "saf-probe-toy-exact";

    public static final String DOC_ID_OVER = "saf-probe-toy-over";

    public static final String DOCUMENTS_MIME_TYPE = "application/epub+zip";

    public static final int BUFFER_SIZE = 8192;

    public static final long MAX_READ_BYTES = 64L * 1024L;

    public static final int OVER_CAP_EXTRA_BYTES = 4096;

    public static final List<String> KNOWN_TOY_DOCUMENT_IDS = Collections.unmodifiableList(
        Arrays.asList(DOC_ID_SMALL, DOC_ID_EXACT, DOC_ID_OVER)
    );

    private static final Set<String> KNOWN_TOY_DOCUMENT_ID_SET = Collections.unmodifiableSet(
        new LinkedHashSet<>(KNOWN_TOY_DOCUMENT_IDS)
    );

    private SafFixtureIdentity() {
    }

    public static boolean isKnownToyDocumentId(String documentId) {
        return documentId != null && KNOWN_TOY_DOCUMENT_ID_SET.contains(documentId);
    }

    public static Uri buildCanonicalDocumentUri(String documentId) {
        return DocumentsContract.buildDocumentUri(AUTHORITY, documentId);
    }

    public static List<Uri> buildKnownCanonicalDocumentUris() {
        List<Uri> uris = new ArrayList<>(KNOWN_TOY_DOCUMENT_IDS.size());
        for (String documentId : KNOWN_TOY_DOCUMENT_IDS) {
            uris.add(buildCanonicalDocumentUri(documentId));
        }
        return Collections.unmodifiableList(uris);
    }

    public static boolean isValidSyntheticDocumentUri(Context context, Uri uri) {
        if (context == null || uri == null) {
            return false;
        }
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            return false;
        }
        if (!AUTHORITY.equals(uri.getAuthority())) {
            return false;
        }
        if (!DocumentsContract.isDocumentUri(context, uri)) {
            return false;
        }
        String documentId;
        try {
            documentId = DocumentsContract.getDocumentId(uri);
        } catch (IllegalArgumentException exception) {
            return false;
        }
        if (!isKnownToyDocumentId(documentId)) {
            return false;
        }
        Uri canonical = buildCanonicalDocumentUri(documentId);
        return uri.equals(canonical);
    }
}
