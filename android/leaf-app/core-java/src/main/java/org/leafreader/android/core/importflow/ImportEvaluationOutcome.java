package org.leafreader.android.core.importflow;

import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.SafeErrorCode;

/**
 * Result of evaluating or resolving an import.
 */
public final class ImportEvaluationOutcome {

    public enum Status {
        IMPORTED,
        DUPLICATE_PRESERVED,
        NEEDS_PERSISTENT_PICK,
        NEEDS_REPLACEMENT_CONFIRMATION,
        NEEDS_PACKAGE_CONFLICT_CHOICE,
        CANCELLED,
        ERROR
    }

    private final Status status;
    private final LibraryBookRecord book;
    private final boolean shouldOpenReader;
    private final String pendingToken;
    private final String existingBookId;
    private final String existingTitle;
    private final String candidateTitle;
    private final boolean canAddSeparately;
    private final boolean locatorReset;
    private final SafeErrorCode errorCode;
    private final String message;

    private ImportEvaluationOutcome(
            Status status,
            LibraryBookRecord book,
            boolean shouldOpenReader,
            String pendingToken,
            String existingBookId,
            String existingTitle,
            String candidateTitle,
            boolean canAddSeparately,
            boolean locatorReset,
            SafeErrorCode errorCode,
            String message) {
        this.status = status;
        this.book = book;
        this.shouldOpenReader = shouldOpenReader;
        this.pendingToken = pendingToken;
        this.existingBookId = existingBookId;
        this.existingTitle = existingTitle;
        this.candidateTitle = candidateTitle;
        this.canAddSeparately = canAddSeparately;
        this.locatorReset = locatorReset;
        this.errorCode = errorCode;
        this.message = message;
    }

    public static ImportEvaluationOutcome imported(LibraryBookRecord book, boolean shouldOpenReader) {
        return new ImportEvaluationOutcome(Status.IMPORTED, book, shouldOpenReader, null, null, null, null, false, false, null, "Book imported.");
    }

    public static ImportEvaluationOutcome duplicatePreserved(LibraryBookRecord book, boolean shouldOpenReader) {
        return duplicatePreserved(book, shouldOpenReader, "This book is already in your library.");
    }

    public static ImportEvaluationOutcome duplicatePreserved(LibraryBookRecord book, boolean shouldOpenReader, String message) {
        return new ImportEvaluationOutcome(Status.DUPLICATE_PRESERVED, book, shouldOpenReader, null, null, null, null, false, false, null, message);
    }

    public static ImportEvaluationOutcome needsPersistentPick(String pendingToken, String candidateTitle) {
        return new ImportEvaluationOutcome(Status.NEEDS_PERSISTENT_PICK, null, false, pendingToken, null, null, candidateTitle, false, false, null,
                "Choose the file again to let Leaf keep access to it.");
    }

    public static ImportEvaluationOutcome needsReplacementConfirmation(String pendingToken, String existingBookId, String existingTitle, String candidateTitle) {
        return new ImportEvaluationOutcome(Status.NEEDS_REPLACEMENT_CONFIRMATION, null, false, pendingToken, existingBookId, existingTitle, candidateTitle, false, false, null,
                "This file has changed since it was added. Replace the existing copy or cancel.");
    }

    public static ImportEvaluationOutcome needsPackageConflictChoice(String pendingToken, String existingBookId, String existingTitle, String candidateTitle) {
        return new ImportEvaluationOutcome(Status.NEEDS_PACKAGE_CONFLICT_CHOICE, null, false, pendingToken, existingBookId, existingTitle, candidateTitle, true, false, null,
                "A different copy of this book is already in your library.");
    }

    public static ImportEvaluationOutcome cancelled() {
        return new ImportEvaluationOutcome(Status.CANCELLED, null, false, null, null, null, null, false, false, SafeErrorCode.CANCELLED, "Import cancelled.");
    }

    public static ImportEvaluationOutcome error(SafeErrorCode code, String message) {
        return new ImportEvaluationOutcome(Status.ERROR, null, false, null, null, null, null, false, false, code, message);
    }

    public static ImportEvaluationOutcome replaced(LibraryBookRecord book, boolean shouldOpenReader, boolean locatorReset) {
        return new ImportEvaluationOutcome(Status.IMPORTED, book, shouldOpenReader, null, null, null, null, false, locatorReset, null,
                locatorReset ? "Book replaced. Reading position was reset." : "Book replaced.");
    }

    public static ImportEvaluationOutcome addedSeparately(LibraryBookRecord book, boolean shouldOpenReader) {
        return new ImportEvaluationOutcome(Status.IMPORTED, book, shouldOpenReader, null, null, null, null, false, false, null, "Book added as a separate copy.");
    }

    public Status status() {
        return status;
    }

    public LibraryBookRecord book() {
        return book;
    }

    public boolean shouldOpenReader() {
        return shouldOpenReader;
    }

    public String pendingToken() {
        return pendingToken;
    }

    public String existingBookId() {
        return existingBookId;
    }

    public String existingTitle() {
        return existingTitle;
    }

    public String candidateTitle() {
        return candidateTitle;
    }

    public boolean canAddSeparately() {
        return canAddSeparately;
    }

    public boolean locatorReset() {
        return locatorReset;
    }

    public SafeErrorCode errorCode() {
        return errorCode;
    }

    public String message() {
        return message;
    }
}
