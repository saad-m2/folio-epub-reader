package org.leafreader.android.core.revalidation;

import java.util.Objects;
import org.leafreader.android.core.importflow.ImportEvaluationOutcome;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;

public final class PreOpenOutcome {

    public enum Status {
        OPENED,
        SOURCE_CHANGED,
        UNAVAILABLE,
        ERASED,
        ERROR
    }

    private final Status status;
    private final ReaderSession session;
    private final LibraryBookRecord book;
    private final ImportEvaluationOutcome conflictOutcome;
    private final SafeErrorCode errorCode;
    private final boolean cloudOfflineHint;
    private final String message;

    private PreOpenOutcome(
            Status status,
            ReaderSession session,
            LibraryBookRecord book,
            ImportEvaluationOutcome conflictOutcome,
            SafeErrorCode errorCode,
            boolean cloudOfflineHint,
            String message) {
        this.status = Objects.requireNonNull(status, "status");
        this.session = session;
        this.book = book;
        this.conflictOutcome = conflictOutcome;
        this.errorCode = errorCode;
        this.cloudOfflineHint = cloudOfflineHint;
        this.message = message == null ? "" : message;
    }

    public static PreOpenOutcome opened(ReaderSession session, LibraryBookRecord book) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(book, "book");
        return new PreOpenOutcome(Status.OPENED, session, book, null, null, false, "");
    }

    public static PreOpenOutcome sourceChanged(LibraryBookRecord book, ImportEvaluationOutcome conflictOutcome, String message) {
        Objects.requireNonNull(book, "book");
        Objects.requireNonNull(conflictOutcome, "conflictOutcome");
        return new PreOpenOutcome(Status.SOURCE_CHANGED, null, book, conflictOutcome, conflictOutcome.errorCode(), false, message);
    }

    public static PreOpenOutcome unavailable(LibraryBookRecord book, boolean cloudOfflineHint, SafeErrorCode errorCode, String message) {
        Objects.requireNonNull(book, "book");
        return new PreOpenOutcome(Status.UNAVAILABLE, null, book, null, errorCode, cloudOfflineHint, message);
    }

    public static PreOpenOutcome erased(String message) {
        return new PreOpenOutcome(Status.ERASED, null, null, null, null, false, message);
    }

    public static PreOpenOutcome error(SafeErrorCode errorCode, String message) {
        return new PreOpenOutcome(Status.ERROR, null, null, null, errorCode, false, message);
    }

    public Status status() {
        return status;
    }

    public ReaderSession session() {
        return session;
    }

    public LibraryBookRecord book() {
        return book;
    }

    public ImportEvaluationOutcome conflictOutcome() {
        return conflictOutcome;
    }

    public SafeErrorCode errorCode() {
        return errorCode;
    }

    public boolean cloudOfflineHint() {
        return cloudOfflineHint;
    }

    public String message() {
        return message;
    }
}