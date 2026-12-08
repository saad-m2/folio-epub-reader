package org.leafreader.spike.sourceaccess.erasure;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.leafreader.spike.sourceaccess.AccessClassifier;
import org.leafreader.spike.sourceaccess.AccessDecision;
import org.leafreader.spike.sourceaccess.AccessObservation;
import org.leafreader.spike.sourceaccess.AccessQuery;
import org.leafreader.spike.sourceaccess.identity.ContentFingerprint;

/**
 * Coordinates import, revalidation, session-guarded writes, and erasure for the A02 proof.
 *
 * <p>This class owns no Android APIs and no storage I/O beyond the injected transactional store.
 * It enforces the A02 safety rules: only {@link AccessDecision#eraseRecordAndProgress()} may erase
 * record/cover/progress, erasure invalidates active sessions atomically, and stale sessions cannot
 * write after replacement, erasure, or removal.
 */
public final class SourceLifecycleCoordinator {

    private final TransactionalStoreBackend store;
    private final AccessClassifier classifier;

    /**
     * Creates a coordinator with the default classifier, which trusts no provider for erasure.
     */
    public SourceLifecycleCoordinator(TransactionalStoreBackend store) {
        this(store, new AccessClassifier());
    }

    /**
     * Creates a coordinator with an explicit classifier. Tests may supply the controlled
     * test-authority classifier via a same-package bridge; production wiring must not widen the
     * test-only factory.
     */
    public SourceLifecycleCoordinator(TransactionalStoreBackend store, AccessClassifier classifier) {
        this.store = Objects.requireNonNull(store, "store");
        this.classifier = Objects.requireNonNull(classifier, "classifier");
    }

    public synchronized ImportOutcome importBook(
            String bookId,
            String documentUri,
            String providerAuthority,
            ContentFingerprint fingerprint,
            String packageIdHint) {
        String normalizedBookId = requireNonBlank(bookId, "bookId");
        String normalizedUri = requireNonBlank(documentUri, "documentUri");
        String normalizedAuthority = requireNonBlank(providerAuthority, "providerAuthority");
        Objects.requireNonNull(fingerprint, "fingerprint");
        String normalizedHint = normalizeOptionalHint(packageIdHint);
        String sha = fingerprint.sha256Hex();

        ErasureRecord uriCollision = store.getRecordByDocumentUri(normalizedUri);
        if (uriCollision != null) {
            if (sha.equals(uriCollision.contentSha256())) {
                return new ImportOutcome(ImportOutcome.Status.DUPLICATE_PRESERVED, uriCollision.bookId());
            }
            return new ImportOutcome(
                    ImportOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, uriCollision.bookId());
        }

        ErasureRecord byId = store.getRecord(normalizedBookId);
        if (byId != null && sha.equals(byId.contentSha256())) {
            return new ImportOutcome(ImportOutcome.Status.DUPLICATE_PRESERVED, byId.bookId());
        }

        for (ErasureRecord existing : store.records()) {
            if (sha.equals(existing.contentSha256())) {
                return new ImportOutcome(ImportOutcome.Status.DUPLICATE_PRESERVED, existing.bookId());
            }
        }

        if (normalizedHint != null) {
            ErasureRecord hintCollision = store.getRecordByPackageIdHint(normalizedHint);
            if (hintCollision != null && !sha.equals(hintCollision.contentSha256())) {
                return new ImportOutcome(
                        ImportOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, hintCollision.bookId());
            }
        }

        if (byId != null) {
            return new ImportOutcome(
                    ImportOutcome.Status.NEEDS_REPLACEMENT_CONFIRMATION, byId.bookId());
        }

        ErasureRecord fresh = new ErasureRecord(
                normalizedBookId,
                normalizedUri,
                normalizedAuthority,
                sha,
                normalizedHint,
                false,
                null,
                0,
                1L);
        TransactionalStoreBackend.Transaction tx = store.beginTransaction();
        try {
            tx.putRecord(fresh);
            tx.commit();
        } catch (RuntimeException e) {
            safeRollback(tx);
            throw e;
        }
        return new ImportOutcome(ImportOutcome.Status.CREATED_FRESH, normalizedBookId);
    }

    public synchronized ImportOutcome confirmReplacement(
            String existingBookId,
            String documentUri,
            String providerAuthority,
            ContentFingerprint fingerprint,
            String packageIdHint,
            boolean userConfirmed) {
        String normalizedBookId = requireNonBlank(existingBookId, "existingBookId");
        String normalizedUri = requireNonBlank(documentUri, "documentUri");
        String normalizedAuthority = requireNonBlank(providerAuthority, "providerAuthority");
        Objects.requireNonNull(fingerprint, "fingerprint");
        String normalizedHint = normalizeOptionalHint(packageIdHint);

        if (!userConfirmed) {
            return new ImportOutcome(ImportOutcome.Status.CONFIRMATION_REQUIRED, normalizedBookId);
        }

        ErasureRecord existing = store.getRecord(normalizedBookId);
        if (existing == null) {
            return new ImportOutcome(
                    ImportOutcome.Status.CONFIRMATION_TARGET_MISSING, normalizedBookId);
        }

        String sha = fingerprint.sha256Hex();
        if (sha.equals(existing.contentSha256())) {
            // Identical bytes do not require destructive replacement; preserve progress.
            return new ImportOutcome(ImportOutcome.Status.DUPLICATE_PRESERVED, existing.bookId());
        }

        // Only replace when the candidate actually matches a stated URI or package-hint collision
        // surface and does not collide with a different stored book.
        boolean uriCollision = normalizedUri.equals(existing.documentUri());
        boolean hintCollision = normalizedHint != null && normalizedHint.equals(existing.packageIdHint());
        if (!uriCollision && !hintCollision) {
            return new ImportOutcome(
                    ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH, normalizedBookId);
        }
        ErasureRecord otherUri = store.getRecordByDocumentUri(normalizedUri);
        if (otherUri != null && !otherUri.bookId().equals(existing.bookId())) {
            return new ImportOutcome(
                    ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH, normalizedBookId);
        }
        if (normalizedHint != null) {
            ErasureRecord otherHint = store.getRecordByPackageIdHint(normalizedHint);
            if (otherHint != null && !otherHint.bookId().equals(existing.bookId())) {
                return new ImportOutcome(
                        ImportOutcome.Status.CONFIRMATION_FINGERPRINT_MISMATCH, normalizedBookId);
            }
        }

        ErasureRecord replacement = new ErasureRecord(
                existing.bookId(),
                normalizedUri,
                normalizedAuthority,
                sha,
                normalizedHint,
                false,
                null,
                0,
                existing.accessGeneration() + 1L);

        TransactionalStoreBackend.Transaction tx = store.beginTransaction();
        try {
            tx.removeSessionsForBook(existing.bookId());
            tx.putRecord(replacement);
            tx.commit();
        } catch (RuntimeException e) {
            safeRollback(tx);
            throw e;
        }
        return new ImportOutcome(ImportOutcome.Status.REPLACED_FRESH, existing.bookId());
    }

    public synchronized ActiveSessionHandle openSession(String bookId, SessionKind kind) {
        String normalizedBookId = requireNonBlank(bookId, "bookId");
        Objects.requireNonNull(kind, "kind");
        ErasureRecord record = store.getRecord(normalizedBookId);
        if (record == null) {
            throw new IllegalStateException("Cannot open session for missing book");
        }
        ActiveSessionHandle handle = new ActiveSessionHandle(
                UUID.randomUUID().toString(),
                record.bookId(),
                kind,
                record.accessGeneration(),
                record.contentSha256());
        TransactionalStoreBackend.Transaction tx = store.beginTransaction();
        try {
            tx.putSession(handle);
            tx.commit();
        } catch (RuntimeException e) {
            safeRollback(tx);
            throw e;
        }
        return handle;
    }

    public synchronized SessionWriteOutcome commitLocatorWrite(
            ActiveSessionHandle handle,
            String locator,
            int progressPercent) {
        Objects.requireNonNull(handle, "handle");
        String normalizedLocator = requireNonBlank(locator, "locator");
        if (progressPercent < 0 || progressPercent > 100) {
            throw new IllegalArgumentException("progressPercent must be between 0 and 100");
        }
        if (handle.kind() != SessionKind.READER) {
            return SessionWriteOutcome.REJECTED_WRONG_SESSION_KIND;
        }
        ActiveSessionHandle active = store.getSession(handle.sessionId());
        if (active == null || !active.equals(handle)) {
            return SessionWriteOutcome.REJECTED_STALE_SESSION;
        }
        ErasureRecord record = store.getRecord(handle.bookId());
        if (record == null) {
            return SessionWriteOutcome.REJECTED_BOOK_MISSING;
        }
        if (record.accessGeneration() != handle.sessionGeneration()
                || !record.contentSha256().equals(handle.contentSha256())) {
            return SessionWriteOutcome.REJECTED_GENERATION_MISMATCH;
        }
        TransactionalStoreBackend.Transaction tx = store.beginTransaction();
        try {
            // Re-check under the same transaction boundary.
            ActiveSessionHandle activeAgain = store.getSession(handle.sessionId());
            ErasureRecord current = store.getRecord(handle.bookId());
            if (activeAgain == null || !activeAgain.equals(handle)) {
                tx.rollback();
                return SessionWriteOutcome.REJECTED_STALE_SESSION;
            }
            if (current == null) {
                tx.rollback();
                return SessionWriteOutcome.REJECTED_BOOK_MISSING;
            }
            if (current.accessGeneration() != handle.sessionGeneration()
                    || !current.contentSha256().equals(handle.contentSha256())) {
                tx.rollback();
                return SessionWriteOutcome.REJECTED_GENERATION_MISMATCH;
            }
            tx.putRecord(current.withProgress(normalizedLocator, progressPercent));
            tx.commit();
        } catch (RuntimeException e) {
            safeRollback(tx);
            throw e;
        }
        return SessionWriteOutcome.ACCEPTED;
    }

    public synchronized SessionWriteOutcome commitTranslationResult(ActiveSessionHandle handle) {
        Objects.requireNonNull(handle, "handle");
        if (handle.kind() != SessionKind.TRANSLATION) {
            return SessionWriteOutcome.REJECTED_WRONG_SESSION_KIND;
        }
        ActiveSessionHandle active = store.getSession(handle.sessionId());
        if (active == null || !active.equals(handle)) {
            return SessionWriteOutcome.REJECTED_STALE_SESSION;
        }
        ErasureRecord record = store.getRecord(handle.bookId());
        if (record == null) {
            return SessionWriteOutcome.REJECTED_BOOK_MISSING;
        }
        if (record.accessGeneration() != handle.sessionGeneration()
                || !record.contentSha256().equals(handle.contentSha256())) {
            return SessionWriteOutcome.REJECTED_GENERATION_MISMATCH;
        }
        // Never persist translation text. The commit is a session-liveness/generation check only.
        return SessionWriteOutcome.ACCEPTED;
    }

    public synchronized RevalidationOutcome revalidate(String bookId, List<AccessObservation> observations) {
        String normalizedBookId = requireNonBlank(bookId, "bookId");
        Objects.requireNonNull(observations, "observations");
        ErasureRecord record = store.getRecord(normalizedBookId);
        if (record == null) {
            return RevalidationOutcome.noSuchBook();
        }

        AccessQuery query = new AccessQuery(
                record.providerAuthority(),
                record.documentUri(),
                record.accessGeneration(),
                observations);
        AccessDecision decision = classifier.classify(query);

        if (!decision.eraseRecordAndProgress()) {
            return RevalidationOutcome.preserved(decision);
        }

        TransactionalStoreBackend.Transaction tx = store.beginTransaction();
        try {
            // Re-read inside transaction boundary.
            ErasureRecord current = store.getRecord(normalizedBookId);
            if (current == null) {
                tx.rollback();
                return RevalidationOutcome.noSuchBook();
            }
            tx.removeSessionsForBook(normalizedBookId);
            tx.removeRecord(normalizedBookId);
            tx.commit();
        } catch (RuntimeException e) {
            safeRollback(tx);
            ErasureRecord stillPresent = store.getRecord(normalizedBookId);
            if (stillPresent != null) {
                return RevalidationOutcome.eraseRolledBack(decision);
            }
            throw e;
        }
        return RevalidationOutcome.erased(decision);
    }

    public synchronized boolean removeFromLeaf(String bookId, boolean userConfirmed) {
        String normalizedBookId = requireNonBlank(bookId, "bookId");
        if (!userConfirmed) {
            return false;
        }
        ErasureRecord existing = store.getRecord(normalizedBookId);
        if (existing == null) {
            return false;
        }
        TransactionalStoreBackend.Transaction tx = store.beginTransaction();
        try {
            ErasureRecord current = store.getRecord(normalizedBookId);
            if (current == null) {
                tx.rollback();
                return false;
            }
            tx.removeSessionsForBook(normalizedBookId);
            tx.removeRecord(normalizedBookId);
            tx.commit();
        } catch (RuntimeException e) {
            safeRollback(tx);
            throw e;
        }
        return true;
    }

    public synchronized ErasureRecord getRecord(String bookId) {
        return store.getRecord(requireNonBlank(bookId, "bookId"));
    }

    public synchronized List<ActiveSessionHandle> activeSessionsForBook(String bookId) {
        return store.sessionsForBook(requireNonBlank(bookId, "bookId"));
    }

    private static void safeRollback(TransactionalStoreBackend.Transaction tx) {
        try {
            tx.rollback();
        } catch (RuntimeException ignored) {
            // Commit already failed/closed the transaction; rollback is best-effort.
        }
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    private static String normalizeOptionalHint(String packageIdHint) {
        if (packageIdHint == null) {
            return null;
        }
        if (packageIdHint.isBlank()) {
            throw new IllegalArgumentException("packageIdHint must be null or non-blank");
        }
        return packageIdHint;
    }
}