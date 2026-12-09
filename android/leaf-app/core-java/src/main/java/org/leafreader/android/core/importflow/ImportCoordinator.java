package org.leafreader.android.core.importflow;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.leafreader.android.core.epub.ValidatedEpub;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.model.UriBindingRecord;
import org.leafreader.android.core.store.LeafLibraryService;
import org.leafreader.android.core.store.LeafStoreBackend;

/**
 * Thread-safe import/conflict coordinator. Pending candidates are in-memory only and bounded by
 * TTL and maximum capacity.
 */
public final class ImportCoordinator {

    static final int MAX_PENDING_CANDIDATES = 32;
    static final long PENDING_TTL_MS = 15L * 60L * 1000L;

    private final Object lock = new Object();
    private final LeafLibraryService libraryService;
    private final LeafStoreBackend store;
    private final LinkedHashMap<String, PendingImportCandidate> pendingByToken =
            new LinkedHashMap<String, PendingImportCandidate>();

    public ImportCoordinator(LeafLibraryService libraryService, LeafStoreBackend store) {
        this.libraryService = Objects.requireNonNull(libraryService, "libraryService");
        this.store = Objects.requireNonNull(store, "store");
    }

    public ImportEvaluationOutcome evaluateValidatedImport(
            ValidatedEpub epub,
            String documentUri,
            String providerAuthority,
            boolean grantPersisted,
            ImportEntryPoint entryPoint,
            long nowMs) {
        return evaluateValidatedImport(epub, documentUri, providerAuthority, grantPersisted, entryPoint, nowMs, null);
    }

    public ImportEvaluationOutcome evaluateValidatedImport(
            ValidatedEpub epub,
            String documentUri,
            String providerAuthority,
            boolean grantPersisted,
            ImportEntryPoint entryPoint,
            long nowMs,
            CoverPersistCallback coverSaver) {
        synchronized (lock) {
            try {
                Objects.requireNonNull(epub, "epub");
                requireNonBlank(documentUri, "documentUri");
                requireNonBlank(providerAuthority, "providerAuthority");
                Objects.requireNonNull(entryPoint, "entryPoint");
                if (nowMs < 0L) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The import request was invalid.");
                }
                evictExpiredAndOverflow(nowMs);

                LibraryBookRecord existingBySha = store.getBookBySha256(epub.sha256());
                if (existingBySha != null) {
                    return handleDuplicate(existingBySha, epub, documentUri, providerAuthority, grantPersisted, entryPoint, nowMs);
                }

                // Temporary grants NEVER create lasting DB rows or commit replacements/conflicts;
                // require the user to pick the saved original with a persistent grant first.
                if (!grantPersisted) {
                    String token = newToken();
                    storePending(token, PendingImportCandidate.temporaryGrant(
                            token,
                            entryPoint,
                            epub,
                            documentUri,
                            providerAuthority,
                            nowMs), nowMs);
                    return ImportEvaluationOutcome.needsPersistentPick(token, epub.title());
                }

                UriBindingRecord uriBinding = store.getUriBindingByUri(documentUri);
                if (uriBinding != null) {
                    LibraryBookRecord existingByUri = store.getBook(uriBinding.bookId());
                    if (existingByUri != null && !existingByUri.contentSha256().equals(epub.sha256())) {
                        String token = newToken();
                        storePending(token, PendingImportCandidate.replacement(
                                token,
                                entryPoint,
                                epub,
                                documentUri,
                                providerAuthority,
                                true,
                                existingByUri.bookId(),
                                existingByUri.title(),
                                false,
                                nowMs), nowMs);
                        return ImportEvaluationOutcome.needsReplacementConfirmation(
                                token,
                                existingByUri.bookId(),
                                existingByUri.title(),
                                epub.title());
                    }
                }

                String hint = epub.packageIdHint();
                if (hint != null && !hint.isBlank()) {
                    LibraryBookRecord existingByHint = store.getBookByPackageIdHint(hint);
                    if (existingByHint != null && !existingByHint.contentSha256().equals(epub.sha256())) {
                        UriBindingRecord existingHintBinding = store.getUriBinding(existingByHint.bookId());
                        boolean distinctUri = existingHintBinding == null || !documentUri.equals(existingHintBinding.documentUri());
                        if (distinctUri) {
                            String token = newToken();
                            storePending(token, PendingImportCandidate.packageConflict(
                                    token,
                                    entryPoint,
                                    epub,
                                    documentUri,
                                    providerAuthority,
                                    true,
                                    existingByHint.bookId(),
                                    existingByHint.title(),
                                    nowMs), nowMs);
                            return ImportEvaluationOutcome.needsPackageConflictChoice(
                                    token,
                                    existingByHint.bookId(),
                                    existingByHint.title(),
                                    epub.title());
                        }
                    }
                }

                return commitNewImport(epub, documentUri, providerAuthority, true, entryPoint, nowMs, coverSaver);
            } catch (IllegalArgumentException e) {
                return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The import request was invalid.");
            }
        }
    }

    public ImportEvaluationOutcome queueExplicitReplacement(
            LibraryBookRecord existing,
            ValidatedEpub epub,
            String documentUri,
            String providerAuthority,
            boolean grantPersisted,
            ImportEntryPoint entryPoint,
            long nowMs) {
        synchronized (lock) {
            try {
                Objects.requireNonNull(existing, "existing");
                Objects.requireNonNull(epub, "epub");
                requireNonBlank(documentUri, "documentUri");
                requireNonBlank(providerAuthority, "providerAuthority");
                Objects.requireNonNull(entryPoint, "entryPoint");
                if (nowMs < 0L) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
                }
                if (!grantPersisted) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_UNREADABLE, "Leaf needs persistent access before replacing this book.");
                }
                LibraryBookRecord current = store.getBook(existing.bookId());
                if (current == null) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.NOT_FOUND, "The original book could not be found.");
                }
                evictExpiredAndOverflow(nowMs);
                String token = newToken();
                storePending(token, PendingImportCandidate.replacement(
                        token,
                        entryPoint,
                        epub,
                        documentUri,
                        providerAuthority,
                        true,
                        current.bookId(),
                        current.title(),
                        false,
                        nowMs), nowMs);
                return ImportEvaluationOutcome.needsReplacementConfirmation(
                        token,
                        current.bookId(),
                        current.title(),
                        epub.title());
            } catch (IllegalArgumentException e) {
                return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
            }
        }
    }

    public ImportEvaluationOutcome resolveConflict(
            String pendingToken,
            String action,
            CoverPersistCallback coverSaver,
            long nowMs) {
        synchronized (lock) {
            try {
                requireNonBlank(pendingToken, "pendingToken");
                requireNonBlank(action, "action");
                Objects.requireNonNull(coverSaver, "coverSaver");
                if (nowMs < 0L) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
                }
                evictExpiredAndOverflow(nowMs);
                PendingImportCandidate pending = pendingByToken.get(pendingToken);
                if (pending == null) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.NOT_FOUND, "The import request is no longer available.");
                }
                if ("cancel".equals(action)) {
                    pendingByToken.remove(pendingToken);
                    return ImportEvaluationOutcome.cancelled();
                }
                if (!pending.grantPersisted()) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "A persistent file grant is required before saving this book.");
                }
                if ("add_separately".equals(action)) {
                    if (!pending.canAddSeparately()) {
                        return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "This import cannot be added as a separate copy.");
                    }
                    ImportEvaluationOutcome outcome = commitNewImport(
                            pending.epub(),
                            pending.documentUri(),
                            pending.providerAuthority(),
                            pending.grantPersisted(),
                            pending.entryPoint(),
                            nowMs,
                            coverSaver);
                    pendingByToken.remove(pendingToken);
                    if (outcome.status() == ImportEvaluationOutcome.Status.IMPORTED) {
                        return ImportEvaluationOutcome.addedSeparately(outcome.book(), outcome.shouldOpenReader());
                    }
                    return outcome;
                }
                if ("replace".equals(action)) {
                    ImportEvaluationOutcome outcome = replaceExisting(pending, coverSaver, nowMs);
                    if (outcome.status() == ImportEvaluationOutcome.Status.IMPORTED
                            || outcome.status() == ImportEvaluationOutcome.Status.ERROR) {
                        pendingByToken.remove(pendingToken);
                    }
                    return outcome;
                }
                return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The requested action is not supported.");
            } catch (IllegalArgumentException e) {
                return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
            }
        }
    }

    public ImportEvaluationOutcome completeTemporaryGrantRecovery(
            String pendingToken,
            ValidatedEpub pickedEpub,
            String pickedUri,
            String pickedAuthority,
            boolean grantPersisted,
            CoverPersistCallback coverSaver,
            long nowMs) {
        synchronized (lock) {
            try {
                requireNonBlank(pendingToken, "pendingToken");
                Objects.requireNonNull(pickedEpub, "pickedEpub");
                requireNonBlank(pickedUri, "pickedUri");
                requireNonBlank(pickedAuthority, "pickedAuthority");
                Objects.requireNonNull(coverSaver, "coverSaver");
                if (nowMs < 0L) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
                }
                evictExpiredAndOverflow(nowMs);
                PendingImportCandidate pending = pendingByToken.get(pendingToken);
                if (pending == null) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.NOT_FOUND, "The import request is no longer available.");
                }
                if (!grantPersisted) {
                    return ImportEvaluationOutcome.needsPersistentPick(pendingToken, pending.epub().title());
                }
                if (!pending.expectedSha256().equals(pickedEpub.sha256())) {
                    return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_CHANGED, "The selected file does not match the book you tried to open.");
                }

                // Re-evaluate using the persistent picked URI. This may produce duplicate/conflict outcomes.
                LibraryBookRecord existingBySha = store.getBookBySha256(pickedEpub.sha256());
                if (existingBySha != null) {
                    ImportEvaluationOutcome outcome = handleDuplicate(existingBySha, pickedEpub, pickedUri, pickedAuthority, true, pending.entryPoint(), nowMs);
                    if (outcome.status() == ImportEvaluationOutcome.Status.DUPLICATE_PRESERVED
                            || outcome.status() == ImportEvaluationOutcome.Status.IMPORTED) {
                        pendingByToken.remove(pendingToken);
                    }
                    return outcome;
                }

                UriBindingRecord uriBinding = store.getUriBindingByUri(pickedUri);
                if (uriBinding != null) {
                    LibraryBookRecord existingByUri = store.getBook(uriBinding.bookId());
                    if (existingByUri != null && !existingByUri.contentSha256().equals(pickedEpub.sha256())) {
                        String replacementToken = newToken();
                        pendingByToken.remove(pendingToken);
                        storePending(replacementToken, PendingImportCandidate.replacement(
                                replacementToken,
                                pending.entryPoint(),
                                pickedEpub,
                                pickedUri,
                                pickedAuthority,
                                true,
                                existingByUri.bookId(),
                                existingByUri.title(),
                                false,
                                nowMs), nowMs);
                        return ImportEvaluationOutcome.needsReplacementConfirmation(
                                replacementToken,
                                existingByUri.bookId(),
                                existingByUri.title(),
                                pickedEpub.title());
                    }
                }

                String hint = pickedEpub.packageIdHint();
                if (hint != null && !hint.isBlank()) {
                    LibraryBookRecord existingByHint = store.getBookByPackageIdHint(hint);
                    if (existingByHint != null && !existingByHint.contentSha256().equals(pickedEpub.sha256())) {
                        UriBindingRecord existingHintBinding = store.getUriBinding(existingByHint.bookId());
                        boolean distinctUri = existingHintBinding == null || !pickedUri.equals(existingHintBinding.documentUri());
                        if (distinctUri) {
                            String conflictToken = newToken();
                            pendingByToken.remove(pendingToken);
                            storePending(conflictToken, PendingImportCandidate.packageConflict(
                                    conflictToken,
                                    pending.entryPoint(),
                                    pickedEpub,
                                    pickedUri,
                                    pickedAuthority,
                                    true,
                                    existingByHint.bookId(),
                                    existingByHint.title(),
                                    nowMs), nowMs);
                            return ImportEvaluationOutcome.needsPackageConflictChoice(
                                    conflictToken,
                                    existingByHint.bookId(),
                                    existingByHint.title(),
                                    pickedEpub.title());
                        }
                    }
                }

                ImportEvaluationOutcome outcome = commitNewImport(pickedEpub, pickedUri, pickedAuthority, true, pending.entryPoint(), nowMs, coverSaver);
                if (outcome.status() == ImportEvaluationOutcome.Status.IMPORTED) {
                    pendingByToken.remove(pendingToken);
                }
                return outcome;
            } catch (IllegalArgumentException e) {
                return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The request was invalid.");
            }
        }
    }

    public boolean hasPendingToken(String pendingToken) {
        synchronized (lock) {
            return pendingToken != null && pendingByToken.containsKey(pendingToken);
        }
    }

    private ImportEvaluationOutcome handleDuplicate(
            LibraryBookRecord existing,
            ValidatedEpub epub,
            String documentUri,
            String providerAuthority,
            boolean grantPersisted,
            ImportEntryPoint entryPoint,
            long nowMs) {
        boolean shouldOpenReader = entryPoint == ImportEntryPoint.OPEN_WITH;
        if (existing.availability() == BookAvailability.RESTORED_NEEDS_RELINK
                || existing.availability() == BookAvailability.PERMISSION_LOST) {
            if (!grantPersisted) {
                String token = newToken();
                storePending(token, PendingImportCandidate.temporaryGrant(
                        token,
                        entryPoint,
                        epub,
                        documentUri,
                        providerAuthority,
                        nowMs), nowMs);
                return ImportEvaluationOutcome.needsPersistentPick(token, existing.title());
            }
            BridgeResult<LibraryBookRecord> relinked = libraryService.relinkRestoredBook(
                    existing.bookId(),
                    new UriBindingRecord(existing.bookId(), documentUri, providerAuthority, true, nowMs),
                    epub.sha256(),
                    nowMs);
            if (!relinked.ok() || relinked.value() == null) {
                SafeErrorCode code = relinked.errorCode() == null ? SafeErrorCode.SOURCE_UNREADABLE : relinked.errorCode();
                return ImportEvaluationOutcome.error(code, "The existing book could not be restored.");
            }
            return ImportEvaluationOutcome.duplicatePreserved(relinked.value(), shouldOpenReader);
        }
        // Preserve existing record/locator/progress as-is.
        return ImportEvaluationOutcome.duplicatePreserved(existing, shouldOpenReader);
    }

    private ImportEvaluationOutcome commitNewImport(
            ValidatedEpub epub,
            String documentUri,
            String providerAuthority,
            boolean grantPersisted,
            ImportEntryPoint entryPoint,
            long nowMs,
            CoverPersistCallback coverSaver) {
        String bookId = UUID.randomUUID().toString();
        String coverKey = null;
        try {
            if (epub.coverBytes() != null && epub.coverMime() != null && coverSaver != null) {
                coverKey = coverSaver.saveCover(bookId, epub.coverMime(), epub.coverBytes());
            }
        } catch (IOException e) {
            return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_UNREADABLE, "The book cover could not be saved.");
        } catch (RuntimeException e) {
            return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_UNREADABLE, "The book cover could not be saved.");
        }

        try {
            LibraryBookRecord record = new LibraryBookRecord(
                    bookId,
                    epub.title(),
                    epub.author(),
                    epub.packageIdHint(),
                    epub.sha256(),
                    epub.byteLength(),
                    0.0,
                    BookAvailability.READABLE,
                    1,
                    null,
                    epub.coverMime(),
                    coverKey,
                    nowMs,
                    0L,
                    nowMs);
            UriBindingRecord binding = new UriBindingRecord(bookId, documentUri, providerAuthority, grantPersisted, nowMs);
            LeafStoreBackend.Transaction tx = store.beginTransaction();
            try {
                UriBindingRecord uriCollision = store.getUriBindingByUri(documentUri);
                if (uriCollision != null) {
                    tx.rollback();
                    deleteCoverQuietly(coverSaver, bookId, coverKey);
                    return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "This file is already linked to a library book.");
                }
                LibraryBookRecord shaCollision = store.getBookBySha256(epub.sha256());
                if (shaCollision != null) {
                    tx.rollback();
                    deleteCoverQuietly(coverSaver, bookId, coverKey);
                    return ImportEvaluationOutcome.duplicatePreserved(shaCollision, entryPoint == ImportEntryPoint.OPEN_WITH);
                }
                tx.putBook(record);
                tx.putUriBinding(binding);
                tx.commit();
            } catch (RuntimeException e) {
                safeRollback(tx);
                deleteCoverQuietly(coverSaver, bookId, coverKey);
                return ImportEvaluationOutcome.error(SafeErrorCode.SERVICE_UNAVAILABLE, "The book could not be saved.");
            }
            boolean shouldOpenReader = entryPoint == ImportEntryPoint.OPEN_WITH;
            return ImportEvaluationOutcome.imported(record, shouldOpenReader);
        } catch (RuntimeException e) {
            deleteCoverQuietly(coverSaver, bookId, coverKey);
            return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The book could not be imported.");
        }
    }

    private ImportEvaluationOutcome replaceExisting(PendingImportCandidate pending, CoverPersistCallback coverSaver, long nowMs) {
        ValidatedEpub epub = pending.epub();
        String bookId = pending.existingBookId();
        if (bookId == null) {
            return ImportEvaluationOutcome.error(SafeErrorCode.INVALID_REQUEST, "The import request was invalid.");
        }
        LibraryBookRecord existing = store.getBook(bookId);
        if (existing == null) {
            return ImportEvaluationOutcome.error(SafeErrorCode.NOT_FOUND, "The original book could not be found.");
        }

        String newCoverKey = existing.coverKey();
        String newCoverMime = existing.coverMime();
        boolean wroteCover = false;
        try {
            if (epub.coverBytes() != null && epub.coverMime() != null) {
                newCoverKey = coverSaver.saveCover(bookId, epub.coverMime(), epub.coverBytes());
                newCoverMime = epub.coverMime();
                wroteCover = true;
            } else {
                // No cover in replacement: keep no cover.
                newCoverKey = null;
                newCoverMime = null;
            }
        } catch (IOException e) {
            return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_UNREADABLE, "The book cover could not be saved.");
        } catch (RuntimeException e) {
            return ImportEvaluationOutcome.error(SafeErrorCode.SOURCE_UNREADABLE, "The book cover could not be saved.");
        }

        BridgeResult<LibraryBookRecord> replaced;
        try {
            replaced = libraryService.commitReplacement(
                    bookId,
                    epub.title(),
                    epub.author(),
                    epub.packageIdHint(),
                    epub.sha256(),
                    epub.byteLength(),
                    new UriBindingRecord(bookId, pending.documentUri(), pending.providerAuthority(), pending.grantPersisted(), nowMs),
                    null,
                    0.0,
                    nowMs,
                    newCoverMime,
                    newCoverKey);
        } catch (RuntimeException e) {
            if (wroteCover) {
                deleteCoverQuietly(coverSaver, bookId, newCoverKey);
            }
            return ImportEvaluationOutcome.error(SafeErrorCode.SERVICE_UNAVAILABLE, "The book could not be replaced.");
        }
        if (!replaced.ok() || replaced.value() == null) {
            if (wroteCover) {
                deleteCoverQuietly(coverSaver, bookId, newCoverKey);
            }
            SafeErrorCode code = replaced.errorCode() == null ? SafeErrorCode.SERVICE_UNAVAILABLE : replaced.errorCode();
            String message = code == SafeErrorCode.SOURCE_CHANGED
                    ? "The selected file has changed. Try again."
                    : "The book could not be replaced.";
            return ImportEvaluationOutcome.error(code, message);
        }

        // Delete old cover only after successful DB commit when it was replaced.
        if (wroteCover && existing.coverKey() != null && !existing.coverKey().equals(newCoverKey)) {
            deleteCoverQuietly(coverSaver, bookId, existing.coverKey());
        }
        if (!wroteCover && existing.coverKey() != null) {
            deleteCoverQuietly(coverSaver, bookId, existing.coverKey());
        }

        boolean shouldOpenReader = pending.entryPoint() == ImportEntryPoint.OPEN_WITH;
        return ImportEvaluationOutcome.replaced(replaced.value(), shouldOpenReader, true);
    }

    private static void safeRollback(LeafStoreBackend.Transaction tx) {
        try {
            tx.rollback();
        } catch (RuntimeException ignored) {
            // Best effort.
        }
    }

    private static void deleteCoverQuietly(CoverPersistCallback coverSaver, String bookId, String coverKey) {
        if (coverSaver == null || coverKey == null) {
            return;
        }
        try {
            coverSaver.deleteCover(bookId, coverKey);
        } catch (Exception ignored) {
            // Best effort cleanup; caller host may also sweep orphan covers.
        }
    }

    public int pendingCount() {
        synchronized (lock) {
            return pendingByToken.size();
        }
    }

    private void storePending(String token, PendingImportCandidate candidate, long nowMs) {
        evictExpiredAndOverflow(nowMs);
        while (pendingByToken.size() >= MAX_PENDING_CANDIDATES) {
            Iterator<String> it = pendingByToken.keySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            it.next();
            it.remove();
        }
        pendingByToken.put(token, candidate);
    }

    private void evictExpiredAndOverflow(long nowMs) {
        Iterator<Map.Entry<String, PendingImportCandidate>> it = pendingByToken.entrySet().iterator();
        while (it.hasNext()) {
            PendingImportCandidate candidate = it.next().getValue();
            if (nowMs - candidate.createdAtEpochMs() > PENDING_TTL_MS) {
                it.remove();
            }
        }
        while (pendingByToken.size() > MAX_PENDING_CANDIDATES) {
            Iterator<String> oldest = pendingByToken.keySet().iterator();
            if (!oldest.hasNext()) {
                break;
            }
            oldest.next();
            oldest.remove();
        }
    }

    private static String newToken() {
        return UUID.randomUUID().toString();
    }

    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    private static final class PendingImportCandidate {
        private final String token;
        private final ImportEntryPoint entryPoint;
        private final ValidatedEpub epub;
        private final String documentUri;
        private final String providerAuthority;
        private final boolean grantPersisted;
        private final String existingBookId;
        private final String existingTitle;
        private final boolean canAddSeparately;
        private final long createdAtEpochMs;

        private PendingImportCandidate(
                String token,
                ImportEntryPoint entryPoint,
                ValidatedEpub epub,
                String documentUri,
                String providerAuthority,
                boolean grantPersisted,
                String existingBookId,
                String existingTitle,
                boolean canAddSeparately,
                long createdAtEpochMs) {
            this.token = token;
            this.entryPoint = entryPoint;
            this.epub = epub;
            this.documentUri = documentUri;
            this.providerAuthority = providerAuthority;
            this.grantPersisted = grantPersisted;
            this.existingBookId = existingBookId;
            this.existingTitle = existingTitle;
            this.canAddSeparately = canAddSeparately;
            this.createdAtEpochMs = createdAtEpochMs;
        }

        static PendingImportCandidate temporaryGrant(
                String token,
                ImportEntryPoint entryPoint,
                ValidatedEpub epub,
                String documentUri,
                String providerAuthority,
                long createdAtEpochMs) {
            return new PendingImportCandidate(token, entryPoint, epub, documentUri, providerAuthority, false, null, null, false, createdAtEpochMs);
        }

        static PendingImportCandidate replacement(
                String token,
                ImportEntryPoint entryPoint,
                ValidatedEpub epub,
                String documentUri,
                String providerAuthority,
                boolean grantPersisted,
                String existingBookId,
                String existingTitle,
                boolean canAddSeparately,
                long createdAtEpochMs) {
            return new PendingImportCandidate(token, entryPoint, epub, documentUri, providerAuthority, grantPersisted, existingBookId, existingTitle, canAddSeparately, createdAtEpochMs);
        }

        static PendingImportCandidate packageConflict(
                String token,
                ImportEntryPoint entryPoint,
                ValidatedEpub epub,
                String documentUri,
                String providerAuthority,
                boolean grantPersisted,
                String existingBookId,
                String existingTitle,
                long createdAtEpochMs) {
            return new PendingImportCandidate(token, entryPoint, epub, documentUri, providerAuthority, grantPersisted, existingBookId, existingTitle, true, createdAtEpochMs);
        }

        long createdAtEpochMs() {
            return createdAtEpochMs;
        }

        String expectedSha256() {
            return epub.sha256();
        }

        ImportEntryPoint entryPoint() {
            return entryPoint;
        }

        ValidatedEpub epub() {
            return epub;
        }

        String documentUri() {
            return documentUri;
        }

        String providerAuthority() {
            return providerAuthority;
        }

        boolean grantPersisted() {
            return grantPersisted;
        }

        String existingBookId() {
            return existingBookId;
        }

        String existingTitle() {
            return existingTitle;
        }

        boolean canAddSeparately() {
            return canAddSeparately;
        }
    }
}
