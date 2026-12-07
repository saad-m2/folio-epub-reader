package org.leafreader.spike.sourceaccess;

/**
 * Provider evidence that may be observed while revalidating a stored document reference.
 *
 * <p>Only {@link #AUTHORITATIVE_DELETION} can establish deletion, and only when the observation
 * is fresh, bound to the exact expected document, has confirmed ownership, and comes from a
 * verified absence authority. The other kinds are deliberately distinct so ambiguous signals
 * cannot be collapsed into deletion proof.
 */
public enum EvidenceKind {
    /** A bounded read succeeded for the exact document at the current generation. */
    READABLE,

    /**
     * A provider-specific, documented positive absence signal for the exact document. This is
     * not the same as {@link #FILE_NOT_FOUND}, {@link #EXISTS_FALSE}, or {@link #MISSING_ROW}.
     */
    AUTHORITATIVE_DELETION,

    /** {@code FileNotFoundException} or an equivalent ENOENT signal. Ambiguous on Android. */
    FILE_NOT_FOUND,

    /**
     * {@code DocumentFile.exists() == false}. AndroidX also returns false when its underlying
     * provider query throws, so this is not deletion proof.
     */
    EXISTS_FALSE,

    /** The provider returned no row for the document URI. A missing row is not deletion proof. */
    MISSING_ROW,

    /**
     * {@code ContentResolver.query(...)} returned a {@code null} {@code Cursor} or
     * {@code openFileDescriptor(...)} / {@code openInputStream(...)} returned {@code null}.
     * Ambiguous on Android; never deletion proof.
     */
    NULL_RESULT,

    /** The provider threw a remote, security, or runtime exception. */
    PROVIDER_EXCEPTION,

    /** The provider or its backing network is offline. */
    OFFLINE,

    /** The document moved or was renamed without a provider deletion signal. */
    MOVED,

    /** The persisted read grant was revoked or is otherwise no longer held. */
    REVOKED_GRANT,

    /** Unclassified, unavailable, or contradictory evidence. Never deletion proof. */
    UNKNOWN
}
