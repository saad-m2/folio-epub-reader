package org.leafreader.spike.sourceaccess.erasure;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Opaque deep-copy snapshot of persisted store state.
 *
 * <p>Snapshots contain only persisted records; active in-memory sessions are intentionally
 * excluded so restore simulates a process restart.
 */
public final class StoreSnapshot {
    private final LinkedHashMap<String, ErasureRecord> records;

    StoreSnapshot(Map<String, ErasureRecord> records) {
        Objects.requireNonNull(records, "records");
        this.records = new LinkedHashMap<>(records);
    }

    LinkedHashMap<String, ErasureRecord> copyRecords() {
        return new LinkedHashMap<>(records);
    }

    public int recordCount() {
        return records.size();
    }
}