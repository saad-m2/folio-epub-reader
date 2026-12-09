package org.leafreader.android.core.revalidation;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.leafreader.android.core.epub.EpubValidationResult;
import org.leafreader.android.core.epub.ValidatedEpub;
import org.leafreader.android.core.importflow.CoverPersistCallback;
import org.leafreader.android.core.importflow.ImportCoordinator;
import org.leafreader.android.core.importflow.ImportEntryPoint;
import org.leafreader.android.core.importflow.ImportEvaluationOutcome;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.model.UriBindingRecord;
import org.leafreader.android.core.store.LeafLibraryService;
import org.leafreader.android.core.store.LeafStoreBackend;

public final class SourceRevalidationCoordinator {

    private final Object lock = new Object();
    private final LeafLibraryService libraryService;
    private final LeafStoreBackend store;
    private final ImportCoordinator importCoordinator;
    private final SourceAccessClassifier classifier;

    public SourceRevalidationCoordinator(
            LeafLibraryService libraryService,
            LeafStoreBackend store,
            ImportCoordinator importCoordinator,
            SourceAccessClassifier classifier) {
        this.libraryService = Objects.requireNonNull(libraryService, "libraryService");
        this.store = Objects.requireNonNull(store, "store");
        this.importCoordinator = Objects.requireNonNull(importCoordinator, "importCoordinator");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
    }

    public RevalidationSummary revalidateAll(SourceProbeAdapter prober, long nowMs) {
        return revalidateAll(prober, null, nowMs);
    }

    public RevalidationSummary revalidateAll(SourceProbeAdapter prober, CoverPersistCallback coverSaver, long nowMs) {
        Objects.requireNonNull(prober, "prober");
        if (nowMs < 0L) {
            throw new IllegalArgumentException("nowMs must be >= 0");
        }
        final List<Snapshot> snapshots;
        synchronized (lock) {
            List<LibraryBookRecord> books = store.listBooksOrderedByLastOpened();
            snapshots = new ArrayList<Snapshot>(books.size());
            for (LibraryBookRecord book : books) {
                snapshots.add(new Snapshot(book.bookId(), book.accessGeneration()));
            }
        }

        int checked = 0;
        int updated = 0;
        int erased = 0;
        for (Snapshot snapshot : snapshots) {
            LibraryBookRecord current;
            UriBindingRecord binding;
            synchronized (lock) {
                current = store.getBook(snapshot.bookId);
                binding = store.getUriBinding(snapshot.bookId);
            }
            if (current == null) {
                continue;
            }
            if (current.accessGeneration() != snapshot.accessGeneration) {
                continue;
            }

            SourceProbeSignal signal;
            if (binding == null) {
                signal = new SourceProbeSignal(
                        SourceProbeSignal.ProbeState.MISSING_BINDING,
                        "unknown",
                        null,
                        false,
                        false);
            } else {
                signal = prober.probeAvailability(current, binding);
            }
            checked++;

            synchronized (lock) {
                LibraryBookRecord latest = store.getBook(snapshot.bookId);
                UriBindingRecord latestBinding = store.getUriBinding(snapshot.bookId);
                if (latest == null) {
                    continue;
                }
                if (latest.accessGeneration() != snapshot.accessGeneration) {
                    continue;
                }
                if (binding == null && latestBinding != null) {
                    continue;
                }
                if (binding != null && latestBinding == null) {
                    continue;
                }
                if (binding != null && latestBinding != null
                        && !binding.documentUri().equals(latestBinding.documentUri())) {
                    continue;
                }

                SourceAccessClassifier.Action action = classifier.classify(signal).action();
                switch (action) {
                    case KEEP_READABLE:
                        if (latest.availability() == BookAvailability.TEMPORARILY_UNAVAILABLE) {
                            BridgeResult<LibraryBookRecord> restored = libraryService.markReadableFromTemporaryUnavailability(
                                    latest.bookId(),
                                    snapshot.accessGeneration,
                                    nowMs);
                            if (restored.ok()) {
                                updated++;
                            }
                        }
                        break;
                    case MARK_PERMISSION_LOST:
                        if (latest.availability() != BookAvailability.PERMISSION_LOST) {
                            BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(
                                    latest.bookId(), BookAvailability.PERMISSION_LOST, nowMs);
                            if (marked.ok()) {
                                updated++;
                            }
                        }
                        break;
                    case MARK_TEMPORARILY_UNAVAILABLE:
                        if (latest.availability() != BookAvailability.TEMPORARILY_UNAVAILABLE) {
                            BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(
                                    latest.bookId(), BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
                            if (marked.ok()) {
                                updated++;
                            }
                        }
                        break;
                    case MARK_RESTORED_NEEDS_RELINK:
                        if (latest.availability() != BookAvailability.RESTORED_NEEDS_RELINK) {
                            BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(
                                    latest.bookId(), BookAvailability.RESTORED_NEEDS_RELINK, nowMs);
                            if (marked.ok()) {
                                updated++;
                            }
                        }
                        break;
                    case ERASE_CONFIRMED_DELETION: {
                        String coverKey = latest.coverKey();
                        String bookId = latest.bookId();
                        BridgeResult<Void> erasedResult = libraryService.eraseOnConfirmedDeletion(bookId);
                        if (erasedResult.ok()) {
                            erased++;
                            updated++;
                            deleteCoverAfterCommit(coverSaver, bookId, coverKey);
                        }
                        break;
                    }
                    default:
                        break;
                }
            }
        }

        List<LibraryBookRecord> finalBooks;
        synchronized (lock) {
            finalBooks = store.listBooksOrderedByLastOpened();
        }
        return new RevalidationSummary(checked, updated, erased, finalBooks);
    }

    public PreOpenOutcome prepareOpenBook(
            String bookId,
            SourceProbeAdapter prober,
            ValidatedEpubSupplier changedEpubValidator,
            long nowMs) {
        return prepareOpenBook(bookId, prober, changedEpubValidator, null, nowMs);
    }

    public PreOpenOutcome prepareOpenBook(
            String bookId,
            SourceProbeAdapter prober,
            ValidatedEpubSupplier changedEpubValidator,
            CoverPersistCallback coverSaver,
            long nowMs) {
        Objects.requireNonNull(bookId, "bookId");
        Objects.requireNonNull(prober, "prober");
        Objects.requireNonNull(changedEpubValidator, "changedEpubValidator");
        if (nowMs < 0L) {
            return PreOpenOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
        }

        final LibraryBookRecord book;
        final UriBindingRecord binding;
        final int expectedGeneration;
        synchronized (lock) {
            book = store.getBook(bookId);
            binding = store.getUriBinding(bookId);
        }
        if (book == null) {
            return PreOpenOutcome.error(SafeErrorCode.NOT_FOUND, "This book could not be found.");
        }
        expectedGeneration = book.accessGeneration();
        if (binding == null) {
            BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(
                    bookId, BookAvailability.RESTORED_NEEDS_RELINK, nowMs);
            LibraryBookRecord unavailable = marked.ok() && marked.value() != null
                    ? marked.value() : book.withAvailability(BookAvailability.RESTORED_NEEDS_RELINK, nowMs);
            return PreOpenOutcome.unavailable(unavailable, false, SafeErrorCode.SOURCE_UNREADABLE,
                    "This book needs its file to be linked again.");
        }

        SourceProbeSignal signal = prober.probeForOpen(book, binding);

        synchronized (lock) {
            LibraryBookRecord latest = store.getBook(bookId);
            UriBindingRecord latestBinding = store.getUriBinding(bookId);
            if (latest == null) {
                return PreOpenOutcome.error(SafeErrorCode.NOT_FOUND, "This book could not be found.");
            }
            if (latest.accessGeneration() != expectedGeneration) {
                return PreOpenOutcome.error(SafeErrorCode.SOURCE_CHANGED, "This book was updated. Try opening it again.");
            }
            if (latestBinding == null || !binding.documentUri().equals(latestBinding.documentUri())) {
                return PreOpenOutcome.error(SafeErrorCode.SOURCE_CHANGED, "This book was updated. Try opening it again.");
            }

            SourceAccessClassifier.Action action = classifier.classify(signal).action();
            switch (action) {
                case ERASE_CONFIRMED_DELETION: {
                    String erasedBookId = latest.bookId();
                    String coverKey = latest.coverKey();
                    BridgeResult<Void> erased = libraryService.eraseOnConfirmedDeletion(erasedBookId);
                    if (!erased.ok()) {
                        SafeErrorCode code = erased.errorCode() == null ? SafeErrorCode.SERVICE_UNAVAILABLE : erased.errorCode();
                        return PreOpenOutcome.error(code, "This book could not be updated.");
                    }
                    deleteCoverAfterCommit(coverSaver, erasedBookId, coverKey);
                    return PreOpenOutcome.erased("This book was removed because the original file was deleted.");
                }
                case MARK_PERMISSION_LOST: {
                    BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(bookId, BookAvailability.PERMISSION_LOST, nowMs);
                    LibraryBookRecord unavailable = marked.ok() && marked.value() != null
                            ? marked.value() : latest.withAvailability(BookAvailability.PERMISSION_LOST, nowMs);
                    return PreOpenOutcome.unavailable(unavailable, false, SafeErrorCode.SOURCE_UNREADABLE,
                            "Leaf no longer has permission to open this file.");
                }
                case MARK_TEMPORARILY_UNAVAILABLE: {
                    BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(bookId, BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
                    LibraryBookRecord unavailable = marked.ok() && marked.value() != null
                            ? marked.value() : latest.withAvailability(BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
                    String msg = signal.cloudNotCachedLocally()
                            ? "This book is not available offline right now."
                            : "This book is temporarily unavailable.";
                    return PreOpenOutcome.unavailable(unavailable, signal.cloudNotCachedLocally(), SafeErrorCode.SOURCE_UNREADABLE, msg);
                }
                case MARK_RESTORED_NEEDS_RELINK: {
                    BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(bookId, BookAvailability.RESTORED_NEEDS_RELINK, nowMs);
                    LibraryBookRecord unavailable = marked.ok() && marked.value() != null
                            ? marked.value() : latest.withAvailability(BookAvailability.RESTORED_NEEDS_RELINK, nowMs);
                    return PreOpenOutcome.unavailable(unavailable, false, SafeErrorCode.SOURCE_UNREADABLE,
                            "This book needs its file to be linked again.");
                }
                case KEEP_READABLE:
                    return handleReadableOpen(latest, binding, signal, changedEpubValidator, expectedGeneration, nowMs);
                default:
                    return PreOpenOutcome.error(SafeErrorCode.SERVICE_UNAVAILABLE, "This book could not be opened.");
            }
        }
    }

    private PreOpenOutcome handleReadableOpen(
            LibraryBookRecord latest,
            UriBindingRecord binding,
            SourceProbeSignal signal,
            ValidatedEpubSupplier changedEpubValidator,
            int expectedGeneration,
            long nowMs) {
        String verifiedSha = signal.verifiedSha256();
        if (verifiedSha == null) {
            BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(
                    latest.bookId(), BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
            LibraryBookRecord unavailable = marked.ok() && marked.value() != null
                    ? marked.value() : latest.withAvailability(BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
            return PreOpenOutcome.unavailable(unavailable, signal.cloudNotCachedLocally(), SafeErrorCode.SOURCE_UNREADABLE,
                    "This book could not be verified right now.");
        }

        if (verifiedSha.equals(latest.contentSha256())) {
            if (latest.availability() == BookAvailability.TEMPORARILY_UNAVAILABLE) {
                BridgeResult<LibraryBookRecord> restored = libraryService.markReadableFromTemporaryUnavailability(
                        latest.bookId(), expectedGeneration, nowMs);
                if (!restored.ok() && restored.errorCode() == SafeErrorCode.SOURCE_CHANGED) {
                    return PreOpenOutcome.error(SafeErrorCode.SOURCE_CHANGED, "This book was updated. Try opening it again.");
                }
            }
            // If permission-lost/restored-needs-relink but probe is readable and SHA matches, require explicit relink
            // path is not possible here (we have a binding) - but openSession enforces READABLE state.
            // Ensure state is READABLE for this generation before opening.
            LibraryBookRecord beforeOpen = store.getBook(latest.bookId());
            if (beforeOpen == null) {
                return PreOpenOutcome.error(SafeErrorCode.NOT_FOUND, "This book could not be found.");
            }
            if (beforeOpen.accessGeneration() != expectedGeneration) {
                return PreOpenOutcome.error(SafeErrorCode.SOURCE_CHANGED, "This book was updated. Try opening it again.");
            }
            if (beforeOpen.availability() == BookAvailability.PERMISSION_LOST
                    || beforeOpen.availability() == BookAvailability.RESTORED_NEEDS_RELINK) {
                // Grant appears restored and fingerprint matches, but keep explicit control: mark readable and preserve progress.
                // Use relink-like restore through markReadable? Not available. Use availability flip.
                BridgeResult<LibraryBookRecord> markedTemp = libraryService.markAvailability(
                        beforeOpen.bookId(), BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
                if (markedTemp.ok()) {
                    libraryService.markReadableFromTemporaryUnavailability(beforeOpen.bookId(), expectedGeneration, nowMs);
                }
            }
            BridgeResult<ReaderSession> opened = libraryService.openSession(latest.bookId(), nowMs);
            if (!opened.ok() || opened.value() == null) {
                SafeErrorCode code = opened.errorCode() == null ? SafeErrorCode.SOURCE_UNREADABLE : opened.errorCode();
                LibraryBookRecord current = store.getBook(latest.bookId());
                LibraryBookRecord unavailableBook = current == null ? latest : current;
                String msg = code == SafeErrorCode.SOURCE_UNREADABLE
                        ? "This book could not be opened."
                        : "This book could not be opened.";
                return PreOpenOutcome.unavailable(unavailableBook, false, code, msg);
            }
            LibraryBookRecord current = store.getBook(latest.bookId());
            return PreOpenOutcome.opened(opened.value(), current == null ? latest : current);
        }

        // Changed fingerprint: invalidate active sessions, preserve record/progress, validate changed source.
        invalidateSessionsPreservingRecord(latest.bookId(), expectedGeneration, nowMs);

        EpubValidationResult validation = changedEpubValidator.validateChangedSource(latest, binding);
        LibraryBookRecord preserved = store.getBook(latest.bookId());
        if (preserved == null) {
            return PreOpenOutcome.error(SafeErrorCode.NOT_FOUND, "This book could not be found.");
        }
        if (preserved.accessGeneration() != expectedGeneration) {
            return PreOpenOutcome.error(SafeErrorCode.SOURCE_CHANGED, "This book was updated. Try opening it again.");
        }
        if (!validation.ok() || validation.value() == null) {
            SafeErrorCode code = validation.errorCode() == null ? SafeErrorCode.INVALID_EPUB : validation.errorCode();
            String msg = validation.message() == null ? "The selected file could not be opened." : validation.message();
            ImportEvaluationOutcome err = ImportEvaluationOutcome.error(code, msg);
            return PreOpenOutcome.sourceChanged(preserved, err,
                    "This EPUB file changed since it was added, but the new file could not be opened.");
        }

        ValidatedEpub changed = validation.value();
        if (changed.sha256().equals(preserved.contentSha256())) {
            BridgeResult<ReaderSession> opened = libraryService.openSession(preserved.bookId(), nowMs);
            if (opened.ok() && opened.value() != null) {
                LibraryBookRecord current = store.getBook(preserved.bookId());
                return PreOpenOutcome.opened(opened.value(), current == null ? preserved : current);
            }
        }

        // Invalidate sessions again before conflict (defensive; no-op if none).
        invalidateSessionsPreservingRecord(preserved.bookId(), expectedGeneration, nowMs);
        LibraryBookRecord conflictBook = store.getBook(preserved.bookId());
        if (conflictBook == null) {
            return PreOpenOutcome.error(SafeErrorCode.NOT_FOUND, "This book could not be found.");
        }
        if (conflictBook.accessGeneration() != expectedGeneration) {
            return PreOpenOutcome.error(SafeErrorCode.SOURCE_CHANGED, "This book was updated. Try opening it again.");
        }

        ImportEvaluationOutcome conflict = importCoordinator.evaluateValidatedImport(
                changed,
                binding.documentUri(),
                binding.providerAuthority(),
                true,
                ImportEntryPoint.OPEN_WITH,
                nowMs);
        return PreOpenOutcome.sourceChanged(conflictBook, conflict,
                "This EPUB file changed since it was added. Review replacement to keep reading.");
    }

    private void invalidateSessionsPreservingRecord(String bookId, int expectedGeneration, long nowMs) {
        synchronized (lock) {
            LibraryBookRecord current = store.getBook(bookId);
            if (current == null || current.accessGeneration() != expectedGeneration) {
                return;
            }
            BookAvailability original = current.availability();
            if (original == BookAvailability.READABLE || original == BookAvailability.TEMPORARILY_UNAVAILABLE) {
                BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(
                        bookId, BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
                if (marked.ok()) {
                    // Restore to READABLE when it was readable before; keep TEMPORARILY_UNAVAILABLE only if that was original.
                    if (original == BookAvailability.READABLE) {
                        libraryService.markReadableFromTemporaryUnavailability(bookId, expectedGeneration, nowMs);
                    }
                }
                return;
            }
            // PERMISSION_LOST / RESTORED_NEEDS_RELINK: markAvailability already invalidates sessions but changes state.
            // Flip through TEMPORARILY_UNAVAILABLE and restore original state.
            BridgeResult<LibraryBookRecord> marked = libraryService.markAvailability(
                    bookId, BookAvailability.TEMPORARILY_UNAVAILABLE, nowMs);
            if (marked.ok()) {
                libraryService.markAvailability(bookId, original, nowMs);
            }
        }
    }

    public ImportEvaluationOutcome relinkExistingBook(
            String bookId,
            ValidatedEpub pickedEpub,
            String pickedUri,
            String pickedAuthority,
            boolean grantPersisted,
            CoverPersistCallback coverSaver,
            long nowMs) {
        Objects.requireNonNull(bookId, "bookId");
        Objects.requireNonNull(pickedEpub, "pickedEpub");
        requireNonBlank(pickedUri, "pickedUri");
        requireNonBlank(pickedAuthority, "pickedAuthority");
        // coverSaver may be null; not required for relink.
        if (nowMs < 0L) {
            return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
        }
        if (!grantPersisted) {
            return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_UNREADABLE,
                    "Leaf needs persistent access to keep this book in your library.");
        }

        synchronized (lock) {
            LibraryBookRecord existing = store.getBook(bookId);
            if (existing == null) {
                return ImportEvaluationOutcome.error(SafeErrorCode.NOT_FOUND, "This book could not be found.");
            }

            if (pickedEpub.sha256().equals(existing.contentSha256())) {
                BridgeResult<LibraryBookRecord> relinked = libraryService.relinkRestoredBook(
                        existing.bookId(),
                        new UriBindingRecord(existing.bookId(), pickedUri, pickedAuthority, true, nowMs),
                        pickedEpub.sha256(),
                        nowMs);
                if (!relinked.ok() || relinked.value() == null) {
                    SafeErrorCode code = relinked.errorCode() == null ? SafeErrorCode.SOURCE_UNREADABLE : relinked.errorCode();
                    String msg = code == SafeErrorCode.SOURCE_CHANGED
                            ? "The selected file does not match this book."
                            : "This book could not be relinked.";
                    return ImportEvaluationOutcome.error(code, msg);
                }
                return ImportEvaluationOutcome.duplicatePreserved(relinked.value(), false,
                        "File access restored. Your reading place was preserved.");
            }

            return importCoordinator.queueExplicitReplacement(
                    existing,
                    pickedEpub,
                    pickedUri,
                    pickedAuthority,
                    true,
                    ImportEntryPoint.PICKER,
                    nowMs);
        }
    }

    private static void deleteCoverAfterCommit(CoverPersistCallback coverSaver, String bookId, String coverKey) {
        if (coverSaver == null || coverKey == null || coverKey.isBlank()) {
            return;
        }
        try {
            coverSaver.deleteCover(bookId, coverKey);
        } catch (Exception ignored) {
            // Best effort. Orphan cover cleanup may happen later.
        }
    }

    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private static final class Snapshot {
        final String bookId;
        final int accessGeneration;

        Snapshot(String bookId, int accessGeneration) {
            this.bookId = bookId;
            this.accessGeneration = accessGeneration;
        }
    }
}