package org.leafreader.android.core.store;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.leafreader.android.core.model.AppSettingsRecord;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.UriBindingRecord;

/**
 * In-memory transactional backend. Models the main library store and the separate backup-excluded
 * URI bindings store as distinct maps committed atomically.
 */
public final class InMemoryLeafStoreBackend implements LeafStoreBackend {

    private final Object lock = new Object();
    private Map<String, LibraryBookRecord> booksById = new HashMap<String, LibraryBookRecord>();
    private Map<String, UriBindingRecord> bindingsByBookId = new HashMap<String, UriBindingRecord>();
    private Map<String, FontRecord> fontsById = new HashMap<String, FontRecord>();
    private AppSettingsRecord settings = null;
    private boolean failNextCommit = false;
    private boolean closed = false;

    /**
     * One-shot test hook: the next commit() will throw before mutating committed state.
     */
    public void failNextCommit() {
        synchronized (lock) {
            this.failNextCommit = true;
        }
    }

    @Override
    public Transaction beginTransaction() {
        synchronized (lock) {
            ensureOpen();
            return new InMemoryTransaction(snapshotState());
        }
    }

    @Override
    public LibraryBookRecord getBook(String bookId) {
        Objects.requireNonNull(bookId, "bookId");
        synchronized (lock) {
            ensureOpen();
            return booksById.get(bookId);
        }
    }

    @Override
    public LibraryBookRecord getBookBySha256(String sha256) {
        Objects.requireNonNull(sha256, "sha256");
        synchronized (lock) {
            ensureOpen();
            for (LibraryBookRecord record : booksById.values()) {
                if (sha256.equals(record.contentSha256())) {
                    return record;
                }
            }
            return null;
        }
    }

    @Override
    public LibraryBookRecord getBookByPackageIdHint(String hint) {
        Objects.requireNonNull(hint, "hint");
        synchronized (lock) {
            ensureOpen();
            for (LibraryBookRecord record : booksById.values()) {
                if (hint.equals(record.packageIdHint())) {
                    return record;
                }
            }
            return null;
        }
    }

    @Override
    public List<LibraryBookRecord> listBooksOrderedByLastOpened() {
        synchronized (lock) {
            ensureOpen();
            List<LibraryBookRecord> list = new ArrayList<LibraryBookRecord>(booksById.values());
            list.sort(new Comparator<LibraryBookRecord>() {
                @Override
                public int compare(LibraryBookRecord a, LibraryBookRecord b) {
                    int cmp = Long.compare(b.lastOpenedAtEpochMs(), a.lastOpenedAtEpochMs());
                    if (cmp != 0) {
                        return cmp;
                    }
                    // Stable, deterministic tie-breaker.
                    return a.bookId().compareTo(b.bookId());
                }
            });
            return list;
        }
    }

    @Override
    public UriBindingRecord getUriBinding(String bookId) {
        Objects.requireNonNull(bookId, "bookId");
        synchronized (lock) {
            ensureOpen();
            return bindingsByBookId.get(bookId);
        }
    }

    @Override
    public UriBindingRecord getUriBindingByUri(String documentUri) {
        Objects.requireNonNull(documentUri, "documentUri");
        synchronized (lock) {
            ensureOpen();
            for (UriBindingRecord record : bindingsByBookId.values()) {
                if (documentUri.equals(record.documentUri())) {
                    return record;
                }
            }
            return null;
        }
    }

    @Override
    public AppSettingsRecord getSettings() {
        synchronized (lock) {
            ensureOpen();
            return settings != null ? settings : AppSettingsRecord.defaults(0L);
        }
    }

    @Override
    public List<FontRecord> listFonts() {
        synchronized (lock) {
            ensureOpen();
            List<FontRecord> list = new ArrayList<FontRecord>(fontsById.values());
            list.sort(new Comparator<FontRecord>() {
                @Override
                public int compare(FontRecord a, FontRecord b) {
                    return a.fontId().compareTo(b.fontId());
                }
            });
            return list;
        }
    }

    @Override
    public FontRecord getFont(String fontId) {
        Objects.requireNonNull(fontId, "fontId");
        synchronized (lock) {
            ensureOpen();
            return fontsById.get(fontId);
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
        }
    }

    private State snapshotState() {
        return new State(
                new HashMap<String, LibraryBookRecord>(booksById),
                new HashMap<String, UriBindingRecord>(bindingsByBookId),
                new HashMap<String, FontRecord>(fontsById),
                settings);
    }

    private void ensureOpen() {
        if (closed) {
            throw new IllegalStateException("Store is closed");
        }
    }

    private static final class State {
        final Map<String, LibraryBookRecord> books;
        final Map<String, UriBindingRecord> bindings;
        final Map<String, FontRecord> fonts;
        AppSettingsRecord settings;

        State(Map<String, LibraryBookRecord> books,
              Map<String, UriBindingRecord> bindings,
              Map<String, FontRecord> fonts,
              AppSettingsRecord settings) {
            this.books = books;
            this.bindings = bindings;
            this.fonts = fonts;
            this.settings = settings;
        }
    }

    private final class InMemoryTransaction implements Transaction {
        private State working;
        private boolean active;

        InMemoryTransaction(State snapshot) {
            this.working = snapshot;
            this.active = true;
        }

        @Override
        public void putBook(LibraryBookRecord record) {
            ensureActive();
            Objects.requireNonNull(record, "record");
            working.books.put(record.bookId(), record);
        }

        @Override
        public void removeBook(String bookId) {
            ensureActive();
            Objects.requireNonNull(bookId, "bookId");
            working.books.remove(bookId);
        }

        @Override
        public void putUriBinding(UriBindingRecord record) {
            ensureActive();
            Objects.requireNonNull(record, "record");
            working.bindings.put(record.bookId(), record);
        }

        @Override
        public void removeUriBinding(String bookId) {
            ensureActive();
            Objects.requireNonNull(bookId, "bookId");
            working.bindings.remove(bookId);
        }

        @Override
        public void putSettings(AppSettingsRecord record) {
            ensureActive();
            Objects.requireNonNull(record, "record");
            working.settings = record;
        }

        @Override
        public void putFont(FontRecord record) {
            ensureActive();
            Objects.requireNonNull(record, "record");
            working.fonts.put(record.fontId(), record);
        }

        @Override
        public void removeFont(String fontId) {
            ensureActive();
            Objects.requireNonNull(fontId, "fontId");
            working.fonts.remove(fontId);
        }

        @Override
        public void commit() {
            ensureActive();
            synchronized (lock) {
                ensureOpen();
                if (failNextCommit) {
                    failNextCommit = false;
                    active = false;
                    throw new IllegalStateException("Injected commit failure");
                }
                booksById = working.books;
                bindingsByBookId = working.bindings;
                fontsById = working.fonts;
                settings = working.settings;
                active = false;
            }
        }

        @Override
        public void rollback() {
            if (!active) {
                return;
            }
            active = false;
            working = null;
        }

        private void ensureActive() {
            if (!active) {
                throw new IllegalStateException("Transaction is not active");
            }
        }
    }
}
