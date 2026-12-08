package org.leafreader.spike.sourceaccess.erasure;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * In-memory {@link TransactionalStoreBackend} for the A02 lifecycle/erasure proof.
 *
 * <p>Supports atomic multi-step commit/rollback, injected commit failure, and restart simulation
 * via snapshot/restore. Snapshots deep-copy persisted records and drop active sessions.
 */
public final class InMemoryTransactionalLibraryStore implements TransactionalStoreBackend {

    private final LinkedHashMap<String, ErasureRecord> records = new LinkedHashMap<>();
    private final LinkedHashMap<String, ActiveSessionHandle> sessions = new LinkedHashMap<>();
    private boolean failNextCommit;
    private boolean transactionActive;

    /**
     * Injects one deterministic commit failure. The next commit attempt throws
     * {@link CommitFailedException} and leaves committed state unchanged.
     */
    public synchronized void failNextCommit() {
        this.failNextCommit = true;
    }

    @Override
    public synchronized ErasureRecord getRecord(String bookId) {
        requireNonBlank(bookId, "bookId");
        return records.get(bookId);
    }

    @Override
    public synchronized ErasureRecord getRecordByDocumentUri(String documentUri) {
        requireNonBlank(documentUri, "documentUri");
        for (ErasureRecord record : records.values()) {
            if (documentUri.equals(record.documentUri())) {
                return record;
            }
        }
        return null;
    }

    @Override
    public synchronized ErasureRecord getRecordByPackageIdHint(String packageIdHint) {
        requireNonBlank(packageIdHint, "packageIdHint");
        for (ErasureRecord record : records.values()) {
            if (packageIdHint.equals(record.packageIdHint())) {
                return record;
            }
        }
        return null;
    }

    @Override
    public synchronized List<ErasureRecord> records() {
        return List.copyOf(records.values());
    }

    @Override
    public synchronized ActiveSessionHandle getSession(String sessionId) {
        requireNonBlank(sessionId, "sessionId");
        return sessions.get(sessionId);
    }

    @Override
    public synchronized List<ActiveSessionHandle> sessionsForBook(String bookId) {
        requireNonBlank(bookId, "bookId");
        List<ActiveSessionHandle> matches = new ArrayList<>();
        for (ActiveSessionHandle session : sessions.values()) {
            if (bookId.equals(session.bookId())) {
                matches.add(session);
            }
        }
        return List.copyOf(matches);
    }

    @Override
    public synchronized Transaction beginTransaction() {
        if (transactionActive) {
            throw new IllegalStateException("transaction already active");
        }
        transactionActive = true;
        return new Tx(new LinkedHashMap<>(records), new LinkedHashMap<>(sessions));
    }

    @Override
    public synchronized StoreSnapshot snapshot() {
        if (transactionActive) {
            throw new IllegalStateException("cannot snapshot during active transaction");
        }
        return new StoreSnapshot(records);
    }

    @Override
    public synchronized void restore(StoreSnapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        if (transactionActive) {
            throw new IllegalStateException("cannot restore during active transaction");
        }
        records.clear();
        records.putAll(snapshot.copyRecords());
        sessions.clear(); // restart drops all in-memory active sessions
        failNextCommit = false;
    }

    synchronized void commit(Tx tx) {
        if (!transactionActive || tx.closed) {
            throw new IllegalStateException("transaction is not active");
        }
        if (failNextCommit) {
            failNextCommit = false;
            tx.closed = true;
            transactionActive = false;
            throw new CommitFailedException("Injected commit failure");
        }
        records.clear();
        records.putAll(tx.stagedRecords);
        sessions.clear();
        sessions.putAll(tx.stagedSessions);
        tx.closed = true;
        transactionActive = false;
    }

    synchronized void rollback(Tx tx) {
        if (!transactionActive || tx.closed) {
            throw new IllegalStateException("transaction is not active");
        }
        tx.closed = true;
        transactionActive = false;
    }

    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    /**
     * Unchecked failure used to simulate a mid-commit backend error.
     */
    public static final class CommitFailedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public CommitFailedException(String message) {
            super(message);
        }
    }

    private final class Tx implements Transaction {
        private final LinkedHashMap<String, ErasureRecord> stagedRecords;
        private final LinkedHashMap<String, ActiveSessionHandle> stagedSessions;
        private boolean closed;

        private Tx(LinkedHashMap<String, ErasureRecord> stagedRecords,
                   LinkedHashMap<String, ActiveSessionHandle> stagedSessions) {
            this.stagedRecords = stagedRecords;
            this.stagedSessions = stagedSessions;
        }

        @Override
        public void putRecord(ErasureRecord record) {
            ensureOpen();
            Objects.requireNonNull(record, "record");
            stagedRecords.put(record.bookId(), record);
        }

        @Override
        public void removeRecord(String bookId) {
            ensureOpen();
            requireNonBlank(bookId, "bookId");
            stagedRecords.remove(bookId);
        }

        @Override
        public void putSession(ActiveSessionHandle session) {
            ensureOpen();
            Objects.requireNonNull(session, "session");
            stagedSessions.put(session.sessionId(), session);
        }

        @Override
        public void removeSession(String sessionId) {
            ensureOpen();
            requireNonBlank(sessionId, "sessionId");
            stagedSessions.remove(sessionId);
        }

        @Override
        public void removeSessionsForBook(String bookId) {
            ensureOpen();
            requireNonBlank(bookId, "bookId");
            stagedSessions.entrySet().removeIf(entry -> bookId.equals(entry.getValue().bookId()));
        }

        @Override
        public void commit() {
            InMemoryTransactionalLibraryStore.this.commit(this);
        }

        @Override
        public void rollback() {
            InMemoryTransactionalLibraryStore.this.rollback(this);
        }

        private void ensureOpen() {
            if (closed) {
                throw new IllegalStateException("transaction is closed");
            }
        }
    }
}