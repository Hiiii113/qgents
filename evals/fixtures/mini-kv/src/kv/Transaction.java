package kv;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * 快照隔离事务。事务内的写先保存在本地写集，提交时统一分配提交序号。
 */
public final class Transaction implements AutoCloseable {
    private final StorageEngine engine;
    private final Snapshot snapshot;
    private final Map<String, Entry> writes = new LinkedHashMap<>();
    private boolean finished;

    Transaction(StorageEngine engine, Snapshot snapshot) {
        this.engine = engine;
        this.snapshot = snapshot;
    }

    public String get(String key) {
        Entry local = writes.get(key);
        if (local != null) {
            return engine.isVisible(local, engine.clock().nowMillis()) ? local.value() : null;
        }
        return engine.get(key);
    }

    public void put(String key, String value) {
        put(key, value, 0);
    }

    public void put(String key, String value, long ttlMillis) {
        Objects.requireNonNull(value, "value");
        long expiresAt = ttlMillis > 0 ? engine.clock().nowMillis() + ttlMillis : Entry.NO_EXPIRY;
        writes.put(key, Entry.put(key, value, expiresAt, 0));
    }

    public void delete(String key) {
        writes.put(key, Entry.delete(key, 0));
    }

    public SortedMap<String, String> scan(String startKey, String endKey) {
        SortedMap<String, String> merged = engine.scanCurrent(startKey, endKey);
        for (Entry local : writes.values()) {
            if (local.key().compareTo(startKey) < 0 || local.key().compareTo(endKey) >= 0) {
                continue;
            }
            if (!merged.containsKey(local.key())) {
                continue;
            }
            if (local.deleted()) {
                merged.remove(local.key());
            } else if (engine.isVisible(local, engine.clock().nowMillis())) {
                merged.put(local.key(), local.value());
            }
        }
        return merged;
    }

    public void commit() {
        ensureOpen();
        finished = true;
        engine.removeActive(this);
        for (Entry local : writes.values()) {
            Entry current = engine.latestEntry(local.key());
            Entry snapshotEntry = engine.latestEntryAt(local.key(), snapshot.sequence());
            boolean changedAfterSnapshot = current != null && current.sequence() > snapshot.sequence();
            boolean sameValue = current != null
                && !current.deleted()
                && snapshotEntry != null
                && Objects.equals(current.value(), snapshotEntry.value());
            if (changedAfterSnapshot && !current.deleted() && !sameValue) {
                throw new ConflictException("write conflict on key: " + local.key());
            }
            engine.applyCommitted(local);
        }
    }

    public void rollback() {
        if (finished) {
            return;
        }
        finished = true;
        engine.removeActive(this);
    }

    @Override
    public void close() {
        rollback();
    }

    Snapshot snapshot() {
        return snapshot;
    }

    private void ensureOpen() {
        if (finished) {
            throw new IllegalStateException("transaction already finished");
        }
    }
}
