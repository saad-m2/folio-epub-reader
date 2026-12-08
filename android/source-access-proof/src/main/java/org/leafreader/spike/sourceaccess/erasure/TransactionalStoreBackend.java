package org.leafreader.spike.sourceaccess.erasure;

import java.util.List;

/**
 * Minimal transactional backend for the erasure/lifecycle proof.
 *
 * <p>Implementations must support atomic multi-step commit/rollback. Persisted snapshots are used
 * to simulate restart and must not carry active in-memory sessions.
 */
public interface TransactionalStoreBackend {

    ErasureRecord getRecord(String bookId);

    ErasureRecord getRecordByDocumentUri(String documentUri);

    ErasureRecord getRecordByPackageIdHint(String packageIdHint);

    List<ErasureRecord> records();

    ActiveSessionHandle getSession(String sessionId);

    List<ActiveSessionHandle> sessionsForBook(String bookId);

    Transaction beginTransaction();

    StoreSnapshot snapshot();

    void restore(StoreSnapshot snapshot);

    interface Transaction {
        void putRecord(ErasureRecord record);

        void removeRecord(String bookId);

        void putSession(ActiveSessionHandle session);

        void removeSession(String sessionId);

        void removeSessionsForBook(String bookId);

        void commit();

        void rollback();
    }
}