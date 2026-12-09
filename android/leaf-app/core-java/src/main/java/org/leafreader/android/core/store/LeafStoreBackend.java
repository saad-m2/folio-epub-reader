package org.leafreader.android.core.store;

import java.util.List;
import org.leafreader.android.core.model.AppSettingsRecord;
import org.leafreader.android.core.model.FontRecord;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.UriBindingRecord;

/**
 * Transactional persistence interface covering BOTH the main library store and the separate
 * backup-excluded device URI bindings store.
 *
 * <p>Implementations must make commit atomic across book/binding/settings/font mutations.
 */
public interface LeafStoreBackend extends AutoCloseable {

    interface Transaction {
        void putBook(LibraryBookRecord record);

        void removeBook(String bookId);

        void putUriBinding(UriBindingRecord record);

        void removeUriBinding(String bookId);

        void putSettings(AppSettingsRecord record);

        void putFont(FontRecord record);

        void removeFont(String fontId);

        void commit();

        void rollback();
    }

    Transaction beginTransaction();

    LibraryBookRecord getBook(String bookId);

    LibraryBookRecord getBookBySha256(String sha256);

    LibraryBookRecord getBookByPackageIdHint(String hint);

    List<LibraryBookRecord> listBooksOrderedByLastOpened();

    UriBindingRecord getUriBinding(String bookId);

    UriBindingRecord getUriBindingByUri(String documentUri);

    AppSettingsRecord getSettings();

    List<FontRecord> listFonts();

    FontRecord getFont(String fontId);

    @Override
    void close();
}
