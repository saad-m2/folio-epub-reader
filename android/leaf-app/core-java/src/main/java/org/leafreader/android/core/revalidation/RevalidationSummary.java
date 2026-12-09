package org.leafreader.android.core.revalidation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import org.leafreader.android.core.model.LibraryBookRecord;

public final class RevalidationSummary {

    private final int checkedCount;
    private final int updatedCount;
    private final int erasedCount;
    private final List<LibraryBookRecord> books;

    public RevalidationSummary(int checkedCount, int updatedCount, int erasedCount, List<LibraryBookRecord> books) {
        if (checkedCount < 0 || updatedCount < 0 || erasedCount < 0) {
            throw new IllegalArgumentException("counts must be >= 0");
        }
        this.checkedCount = checkedCount;
        this.updatedCount = updatedCount;
        this.erasedCount = erasedCount;
        Objects.requireNonNull(books, "books");
        this.books = Collections.unmodifiableList(new ArrayList<LibraryBookRecord>(books));
    }

    public int checkedCount() {
        return checkedCount;
    }

    public int updatedCount() {
        return updatedCount;
    }

    public int erasedCount() {
        return erasedCount;
    }

    public List<LibraryBookRecord> books() {
        return books;
    }
}