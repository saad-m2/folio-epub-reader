package org.leafreader.android.core.store;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.leafreader.android.core.bridge.BridgeRequestValidator;
import org.leafreader.android.core.model.AppSettingsRecord;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.model.UriBindingRecord;

/**
 * Thread-safe domain coordinator over a transactional store backend.
 *
 * <p>Active reader sessions are in-memory only and NEVER persisted.
 */
public final class LeafLibraryService {

    private static final int MAX_LOCATOR_JSON_CHARS = 16_384;
    private static final int MAX_APPEARANCE_JSON_CHARS = 16_384;

    private final Object lock = new Object();
    private final LeafStoreBackend store;
    private final Map<String, ReaderSession> sessionsById = new HashMap<String, ReaderSession>();

    public LeafLibraryService(LeafStoreBackend store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public BridgeResult<LibraryBookRecord> importBook(
            String title,
            String author,
            String packageIdHint,
            String sha256,
            long byteLength,
            UriBindingRecord uriBinding,
            String coverMime,
            String coverKey,
            long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                Objects.requireNonNull(uriBinding, "uriBinding");
                BridgeRequestValidator.requireNonBlank(title, "title");
                BridgeRequestValidator.requireNonBlank(author, "author");
                BridgeRequestValidator.requireSha256(sha256);
                if (byteLength <= 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }

                String normalizedHint = normalizeOptionalHint(packageIdHint);
                String normalizedCoverMime = normalizeOptional(coverMime);
                String normalizedCoverKey = normalizeOptional(coverKey);

                UriBindingRecord existingByUri = store.getUriBindingByUri(uriBinding.documentUri());
                if (existingByUri != null) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }

                String bookId = UUID.randomUUID().toString();
                LibraryBookRecord book = new LibraryBookRecord(
                        bookId,
                        title,
                        author,
                        normalizedHint,
                        sha256,
                        byteLength,
                        0.0,
                        BookAvailability.READABLE,
                        1,
                        null,
                        normalizedCoverMime,
                        normalizedCoverKey,
                        nowMs,
                        0L,
                        nowMs);
                UriBindingRecord binding = new UriBindingRecord(
                        bookId,
                        uriBinding.documentUri(),
                        uriBinding.providerAuthority(),
                        uriBinding.grantPersisted(),
                        nowMs);

                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    // Re-check under transaction boundary.
                    UriBindingRecord uriCollision = store.getUriBindingByUri(uriBinding.documentUri());
                    if (uriCollision != null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                    }
                    tx.putBook(book);
                    tx.putUriBinding(binding);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                return BridgeResult.ok(book, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<Integer> reconcileRestoredRecords(long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            if (nowMs < 0L) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
            int affected = 0;
            List<LibraryBookRecord> books = store.listBooksOrderedByLastOpened();
            for (LibraryBookRecord book : books) {
                UriBindingRecord binding = store.getUriBinding(book.bookId());
                if (binding == null) {
                    LeafStoreBackend.Transaction tx = store.beginTransaction();
                    try {
                        LibraryBookRecord current = store.getBook(book.bookId());
                        UriBindingRecord currentBinding = store.getUriBinding(book.bookId());
                        if (current == null || currentBinding != null) {
                            tx.rollback();
                            continue;
                        }
                        if (current.availability() == BookAvailability.RESTORED_NEEDS_RELINK) {
                            tx.rollback();
                            invalidateSessionsForBook(current.bookId());
                            continue;
                        }
                        LibraryBookRecord updated = current.withAvailability(
                                BookAvailability.RESTORED_NEEDS_RELINK, nowMs);
                        tx.putBook(updated);
                        tx.commit();
                        invalidateSessionsForBook(current.bookId());
                        affected++;
                    } catch (RuntimeException e) {
                        safeRollback(tx);
                        throw e;
                    }
                }
            }
            return BridgeResult.ok(Integer.valueOf(affected), cid);
        }
    }

    public BridgeResult<LibraryBookRecord> relinkRestoredBook(
            String bookId,
            UriBindingRecord newUriBinding,
            String verifiedSha256,
            long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                Objects.requireNonNull(newUriBinding, "newUriBinding");
                BridgeRequestValidator.requireSha256(verifiedSha256);
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                LibraryBookRecord book = store.getBook(bookId);
                if (book == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                if (!book.contentSha256().equals(verifiedSha256)) {
                    return BridgeResult.error(SafeErrorCode.SOURCE_CHANGED, cid);
                }

                int newGeneration = book.accessGeneration() + 1;
                LibraryBookRecord updated = book.withRelinkedBindingPreservedProgress(newGeneration, nowMs);
                UriBindingRecord binding = new UriBindingRecord(
                        bookId,
                        newUriBinding.documentUri(),
                        newUriBinding.providerAuthority(),
                        newUriBinding.grantPersisted(),
                        nowMs);

                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    if (!current.contentSha256().equals(verifiedSha256)) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.SOURCE_CHANGED, cid);
                    }
                    tx.putBook(updated);
                    tx.putUriBinding(binding);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                invalidateSessionsForBook(bookId);
                return BridgeResult.ok(updated, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<LibraryBookRecord> commitReplacement(
            String bookId,
            String newTitle,
            String newAuthor,
            String newPackageIdHint,
            String newSha256,
            long newByteLength,
            UriBindingRecord newUriBinding,
            String preservedLocatorJson,
            double preservedProgress,
            long nowMs) {
        return commitReplacement(
                bookId,
                newTitle,
                newAuthor,
                newPackageIdHint,
                newSha256,
                newByteLength,
                newUriBinding,
                preservedLocatorJson,
                preservedProgress,
                nowMs,
                null,
                null,
                false);
    }

    public BridgeResult<LibraryBookRecord> commitReplacement(
            String bookId,
            String newTitle,
            String newAuthor,
            String newPackageIdHint,
            String newSha256,
            long newByteLength,
            UriBindingRecord newUriBinding,
            String preservedLocatorJson,
            double preservedProgress,
            long nowMs,
            String newCoverMime,
            String newCoverKey) {
        return commitReplacement(
                bookId,
                newTitle,
                newAuthor,
                newPackageIdHint,
                newSha256,
                newByteLength,
                newUriBinding,
                preservedLocatorJson,
                preservedProgress,
                nowMs,
                newCoverMime,
                newCoverKey,
                true);
    }

    private BridgeResult<LibraryBookRecord> commitReplacement(
            String bookId,
            String newTitle,
            String newAuthor,
            String newPackageIdHint,
            String newSha256,
            long newByteLength,
            UriBindingRecord newUriBinding,
            String preservedLocatorJson,
            double preservedProgress,
            long nowMs,
            String newCoverMime,
            String newCoverKey,
            boolean updateCover) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                BridgeRequestValidator.requireNonBlank(newTitle, "newTitle");
                BridgeRequestValidator.requireNonBlank(newAuthor, "newAuthor");
                BridgeRequestValidator.requireSha256(newSha256);
                Objects.requireNonNull(newUriBinding, "newUriBinding");
                if (newByteLength <= 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (Double.isNaN(preservedProgress) || preservedProgress < 0.0 || preservedProgress > 1.0) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                String normalizedHint = normalizeOptionalHint(newPackageIdHint);
                String normalizedLocator = normalizeNullableBoundedJson(preservedLocatorJson, "preservedLocatorJson");
                double finalProgress = preservedProgress;
                String finalLocator = normalizedLocator;
                if (finalLocator == null) {
                    finalProgress = 0.0;
                }
                String normalizedCoverMime = normalizeOptional(newCoverMime);
                String normalizedCoverKey = normalizeOptional(newCoverKey);
                if ((normalizedCoverMime == null) != (normalizedCoverKey == null)) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }

                LibraryBookRecord existing = store.getBook(bookId);
                if (existing == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }

                int newGeneration = existing.accessGeneration() + 1;
                LibraryBookRecord replacement = existing.withReplacement(
                        newTitle,
                        newAuthor,
                        normalizedHint,
                        newSha256,
                        newByteLength,
                        finalLocator,
                        finalProgress,
                        newGeneration,
                        nowMs);
                if (updateCover) {
                    replacement = new LibraryBookRecord(
                            replacement.bookId(),
                            replacement.title(),
                            replacement.author(),
                            replacement.packageIdHint(),
                            replacement.contentSha256(),
                            replacement.byteLength(),
                            replacement.progress(),
                            replacement.availability(),
                            replacement.accessGeneration(),
                            replacement.locatorJson(),
                            normalizedCoverMime,
                            normalizedCoverKey,
                            replacement.addedAtEpochMs(),
                            replacement.lastOpenedAtEpochMs(),
                            replacement.updatedAtEpochMs(),
                            replacement.positionUpdatedAtEpochMs(),
                            replacement.positionUpdatedBy(),
                            replacement.positionSyncInitialized());
                }
                UriBindingRecord binding = new UriBindingRecord(
                        bookId,
                        newUriBinding.documentUri(),
                        newUriBinding.providerAuthority(),
                        newUriBinding.grantPersisted(),
                        nowMs);

                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    // Ensure no other book owns the target URI.
                    UriBindingRecord uriOwner = store.getUriBindingByUri(newUriBinding.documentUri());
                    if (uriOwner != null && !uriOwner.bookId().equals(bookId)) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                    }
                    tx.putBook(replacement);
                    tx.putUriBinding(binding);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    // Do NOT invalidate sessions on rollback: state must remain unchanged.
                    throw e;
                }
                invalidateSessionsForBook(bookId);
                return BridgeResult.ok(replacement, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<ReaderSession> openSession(String bookId, long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                LibraryBookRecord book = store.getBook(bookId);
                if (book == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                UriBindingRecord binding = store.getUriBinding(bookId);
                if (book.availability() != BookAvailability.READABLE || binding == null) {
                    if (binding == null && book.availability() != BookAvailability.RESTORED_NEEDS_RELINK) {
                        LeafStoreBackend.Transaction tx = store.beginTransaction();
                        try {
                            LibraryBookRecord current = store.getBook(bookId);
                            if (current != null && store.getUriBinding(bookId) == null) {
                                tx.putBook(current.withAvailability(BookAvailability.RESTORED_NEEDS_RELINK, nowMs));
                                tx.commit();
                                invalidateSessionsForBook(bookId);
                            } else {
                                tx.rollback();
                            }
                        } catch (RuntimeException e) {
                            safeRollback(tx);
                            throw e;
                        }
                    }
                    return BridgeResult.error(SafeErrorCode.SOURCE_UNREADABLE, cid);
                }

                ReaderSession session = new ReaderSession(
                        UUID.randomUUID().toString(),
                        book.bookId(),
                        book.accessGeneration(),
                        nowMs);
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    UriBindingRecord currentBinding = store.getUriBinding(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    if (current.availability() != BookAvailability.READABLE || currentBinding == null) {
                        if (currentBinding == null && current.availability() != BookAvailability.RESTORED_NEEDS_RELINK) {
                            tx.putBook(current.withAvailability(BookAvailability.RESTORED_NEEDS_RELINK, nowMs));
                            tx.commit();
                            invalidateSessionsForBook(bookId);
                        } else {
                            tx.rollback();
                        }
                        return BridgeResult.error(SafeErrorCode.SOURCE_UNREADABLE, cid);
                    }
                    tx.putBook(current.withLastOpened(nowMs));
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                sessionsById.put(session.sessionId(), session);
                return BridgeResult.ok(session, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<Void> closeSession(String sessionId) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(sessionId, "sessionId");
                ReaderSession removed = sessionsById.remove(sessionId);
                if (removed == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                return BridgeResult.ok(null, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<ReaderSession> getActiveSession(String sessionId) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(sessionId, "sessionId");
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
            ReaderSession session = sessionsById.get(sessionId);
            if (session == null) {
                return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
            }
            LibraryBookRecord book = store.getBook(session.bookId());
            if (book == null) {
                sessionsById.remove(sessionId);
                return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
            }
            UriBindingRecord binding = store.getUriBinding(session.bookId());
            if (session.accessGeneration() != book.accessGeneration()
                    || book.availability() != BookAvailability.READABLE
                    || binding == null) {
                if (session.accessGeneration() != book.accessGeneration()
                        || book.availability() != BookAvailability.READABLE) {
                    sessionsById.remove(sessionId);
                }
                return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
            }
            return BridgeResult.ok(session, cid);
        }
    }

    public BridgeResult<LibraryBookRecord> saveLocator(
            String sessionId,
            String bookId,
            String locatorJson,
            double progress,
            long nowMs) {
        return saveLocator(sessionId, bookId, locatorJson, progress, nowMs, null);
    }

    public BridgeResult<LibraryBookRecord> saveLocator(
            String sessionId,
            String bookId,
            String locatorJson,
            double progress,
            long nowMs,
            String localDeviceId) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(sessionId, "sessionId");
                requireUuid(bookId, "bookId");
                if (localDeviceId != null) {
                    requireUuid(localDeviceId, "localDeviceId");
                }
                if (Double.isNaN(progress) || progress < 0.0 || progress > 1.0) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                String normalizedLocator = normalizeNullableBoundedJson(locatorJson, "locatorJson");

                ReaderSession session = sessionsById.get(sessionId);
                if (session == null) {
                    return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
                }
                if (!session.bookId().equals(bookId)) {
                    return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
                }
                LibraryBookRecord book = store.getBook(bookId);
                if (book == null) {
                    // Stale session pointing at removed book.
                    sessionsById.remove(sessionId);
                    return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
                }
                if (session.accessGeneration() != book.accessGeneration()) {
                    return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
                }

                LibraryBookRecord updated = book.withLocatorAndProgress(normalizedLocator, progress, nowMs, localDeviceId);
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    ReaderSession active = sessionsById.get(sessionId);
                    LibraryBookRecord current = store.getBook(bookId);
                    if (active == null || !active.bookId().equals(bookId)) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
                    }
                    if (current == null) {
                        tx.rollback();
                        sessionsById.remove(sessionId);
                        return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
                    }
                    if (active.accessGeneration() != current.accessGeneration()) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.UNAUTHORIZED, cid);
                    }
                    updated = current.withLocatorAndProgress(normalizedLocator, progress, nowMs, localDeviceId);
                    tx.putBook(updated);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                return BridgeResult.ok(updated, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    /**
     * Session-independent synced position update for E08 peer sync.
     * Validates locator bounds and progress without invalidating active reader sessions.
     */
    public BridgeResult<LibraryBookRecord> applySyncedLocator(
            String bookId,
            String locatorJson,
            double progress,
            long positionUpdatedAtMs,
            String positionUpdatedBy,
            long remoteLastOpenedAtMs,
            long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                if (positionUpdatedBy != null) {
                    requireUuid(positionUpdatedBy, "positionUpdatedBy");
                }
                if (Double.isNaN(progress) || progress < 0.0 || progress > 1.0) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (positionUpdatedAtMs < 0L || remoteLastOpenedAtMs < 0L || nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                String normalizedLocator = normalizeNullableBoundedJson(locatorJson, "locatorJson");
                LibraryBookRecord existing = store.getBook(bookId);
                if (existing == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                LibraryBookRecord updated;
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    updated = current.withSyncedPosition(
                            normalizedLocator,
                            progress,
                            positionUpdatedAtMs,
                            positionUpdatedBy,
                            remoteLastOpenedAtMs,
                            nowMs);
                    tx.putBook(updated);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                return BridgeResult.ok(updated, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<LibraryBookRecord> markPositionKeepFresh(
            String bookId,
            String localDeviceId,
            long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                requireUuid(localDeviceId, "localDeviceId");
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                LibraryBookRecord existing = store.getBook(bookId);
                if (existing == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                LibraryBookRecord updated;
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    updated = current.withPositionKeepFresh(localDeviceId, nowMs);
                    tx.putBook(updated);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                return BridgeResult.ok(updated, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<List<LibraryBookRecord>> listBooks() {
        synchronized (lock) {
            return BridgeResult.ok(store.listBooksOrderedByLastOpened(), newCorrelationId());
        }
    }

    public BridgeResult<Void> removeBook(String bookId, boolean confirmed) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                if (!confirmed) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                LibraryBookRecord existing = store.getBook(bookId);
                if (existing == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    tx.removeBook(bookId);
                    tx.removeUriBinding(bookId);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                invalidateSessionsForBook(bookId);
                return BridgeResult.ok(null, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<Void> eraseOnConfirmedDeletion(String bookId) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                LibraryBookRecord existing = store.getBook(bookId);
                UriBindingRecord existingBinding = store.getUriBinding(bookId);
                if (existing == null && existingBinding == null) {
                    // Already absent; still ensure no stale sessions.
                    invalidateSessionsForBook(bookId);
                    return BridgeResult.ok(null, cid);
                }
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    tx.removeBook(bookId);
                    tx.removeUriBinding(bookId);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                invalidateSessionsForBook(bookId);
                return BridgeResult.ok(null, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<LibraryBookRecord> markAvailability(String bookId, BookAvailability availability, long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                Objects.requireNonNull(availability, "availability");
                if (availability != BookAvailability.PERMISSION_LOST
                        && availability != BookAvailability.TEMPORARILY_UNAVAILABLE
                        && availability != BookAvailability.RESTORED_NEEDS_RELINK) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                LibraryBookRecord book = store.getBook(bookId);
                if (book == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                LibraryBookRecord updated = book.withAvailability(availability, nowMs);
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    tx.putBook(current.withAvailability(availability, nowMs));
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                invalidateSessionsForBook(bookId);
                return BridgeResult.ok(updated, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    /**
     * Restores a TEMPORARILY_UNAVAILABLE book to READABLE only when the access generation still
     * matches the probed generation. Preserves locator/progress and does not invalidate sessions.
     */
    public BridgeResult<LibraryBookRecord> markReadableFromTemporaryUnavailability(
            String bookId,
            int expectedGeneration,
            long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                requireUuid(bookId, "bookId");
                if (expectedGeneration < 1) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                LibraryBookRecord book = store.getBook(bookId);
                if (book == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                if (book.accessGeneration() != expectedGeneration) {
                    return BridgeResult.error(SafeErrorCode.SOURCE_CHANGED, cid);
                }
                if (book.availability() != BookAvailability.TEMPORARILY_UNAVAILABLE) {
                    // Already readable or in a different state; no-op success when readable.
                    if (book.availability() == BookAvailability.READABLE) {
                        return BridgeResult.ok(book, cid);
                    }
                    return BridgeResult.error(SafeErrorCode.SOURCE_UNREADABLE, cid);
                }
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    LibraryBookRecord current = store.getBook(bookId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    if (current.accessGeneration() != expectedGeneration) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.SOURCE_CHANGED, cid);
                    }
                    if (current.availability() != BookAvailability.TEMPORARILY_UNAVAILABLE) {
                        tx.rollback();
                        if (current.availability() == BookAvailability.READABLE) {
                            return BridgeResult.ok(current, cid);
                        }
                        return BridgeResult.error(SafeErrorCode.SOURCE_UNREADABLE, cid);
                    }
                    LibraryBookRecord updated = current.withAvailability(BookAvailability.READABLE, nowMs);
                    tx.putBook(updated);
                    tx.commit();
                    return BridgeResult.ok(updated, cid);
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<AppSettingsRecord> getSettings() {
        synchronized (lock) {
            String cid = newCorrelationId();
            AppSettingsRecord settings = store.getSettings();
            return BridgeResult.ok(settings, cid);
        }
    }

    public BridgeResult<AppSettingsRecord> saveSettings(
            String mode,
            String pageLayout,
            String appearanceJson,
            long nowMs) {
        return saveSettings(mode, pageLayout, appearanceJson, nowMs, null, null);
    }

    public BridgeResult<AppSettingsRecord> saveSettings(
            String mode,
            String pageLayout,
            String appearanceJson,
            long nowMs,
            String updatedBy,
            String preferredFontFamily) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                BridgeRequestValidator.requireValidMode(mode);
                BridgeRequestValidator.requireValidPageLayout(pageLayout);
                String normalizedAppearance = normalizeNullableBoundedJson(appearanceJson, "appearanceJson");
                if (normalizedAppearance != null && normalizedAppearance.length() > MAX_APPEARANCE_JSON_CHARS) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                String normalizedUpdatedBy = normalizeOptional(updatedBy);
                if (normalizedUpdatedBy != null) {
                    requireUuid(normalizedUpdatedBy, "updatedBy");
                }
                String normalizedPrefFont = normalizeOptional(preferredFontFamily);
                AppSettingsRecord record = new AppSettingsRecord(
                        mode,
                        pageLayout,
                        normalizedAppearance,
                        nowMs,
                        normalizedUpdatedBy,
                        normalizedPrefFont);
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    tx.putSettings(record);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                return BridgeResult.ok(record, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<List<FontRecord>> listFonts() {
        synchronized (lock) {
            String cid = newCorrelationId();
            return BridgeResult.ok(store.listFonts(), cid);
        }
    }

    public BridgeResult<FontRecord> registerFont(
            String fontId,
            String familyName,
            String sourceKind,
            String fileKey,
            long nowMs) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                BridgeRequestValidator.requireValidFontId(fontId);
                BridgeRequestValidator.requireValidFontFamily(familyName);
                BridgeRequestValidator.requireNonBlank(sourceKind, "sourceKind");
                BridgeRequestValidator.requireNonBlank(fileKey, "fileKey");
                if (nowMs < 0L) {
                    return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
                }
                FontRecord record = new FontRecord(fontId, familyName, sourceKind, fileKey, nowMs);
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    tx.putFont(record);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                return BridgeResult.ok(record, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    public BridgeResult<Void> removeFont(String fontId) {
        synchronized (lock) {
            String cid = newCorrelationId();
            try {
                BridgeRequestValidator.requireValidFontId(fontId);
                FontRecord existing = store.getFont(fontId);
                if (existing == null) {
                    return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                }
                LeafStoreBackend.Transaction tx = store.beginTransaction();
                try {
                    FontRecord current = store.getFont(fontId);
                    if (current == null) {
                        tx.rollback();
                        return BridgeResult.error(SafeErrorCode.NOT_FOUND, cid);
                    }
                    tx.removeFont(fontId);
                    tx.commit();
                } catch (RuntimeException e) {
                    safeRollback(tx);
                    throw e;
                }
                return BridgeResult.ok(null, cid);
            } catch (IllegalArgumentException e) {
                return BridgeResult.error(SafeErrorCode.INVALID_REQUEST, cid);
            }
        }
    }

    /**
     * Visible for tests/diagnostics within the package; not a persistence API.
     */
    public boolean hasActiveSession(String sessionId) {
        synchronized (lock) {
            return sessionsById.containsKey(sessionId);
        }
    }

    public int activeSessionCountForBook(String bookId) {
        synchronized (lock) {
            int count = 0;
            for (ReaderSession session : sessionsById.values()) {
                if (session.bookId().equals(bookId)) {
                    count++;
                }
            }
            return count;
        }
    }

    private void invalidateSessionsForBook(String bookId) {
        Iterator<Map.Entry<String, ReaderSession>> it = sessionsById.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, ReaderSession> entry = it.next();
            if (entry.getValue().bookId().equals(bookId)) {
                it.remove();
            }
        }
    }

    private static void safeRollback(LeafStoreBackend.Transaction tx) {
        try {
            tx.rollback();
        } catch (RuntimeException ignored) {
            // Best-effort rollback; commit already failed or tx is closed.
        }
    }

    private static String newCorrelationId() {
        return UUID.randomUUID().toString();
    }

    private static void requireUuid(String value, String name) {
        if (!BridgeRequestValidator.isValidUuid(value)) {
            throw new IllegalArgumentException(name + " must be a valid UUID");
        }
    }

    private static String normalizeOptional(String value) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            return null;
        }
        return value;
    }

    private static String normalizeOptionalHint(String value) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException("packageIdHint must be null or non-blank");
        }
        return value;
    }

    private static String normalizeNullableBoundedJson(String value, String name) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must be null or non-blank");
        }
        if (value.length() > MAX_LOCATOR_JSON_CHARS) {
            throw new IllegalArgumentException(name + " is too large");
        }
        if (BridgeRequestValidator.containsForbiddenTextKey(value)) {
            throw new IllegalArgumentException(name + " contains forbidden key");
        }
        return value;
    }
}
