package kv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * 轻量持久化 KV 引擎主入口。
 *
 * <p>内存表保存尚未落段的版本，WAL 保证崩溃恢复，SSTable 保存不可变历史段。
 */
public final class StorageEngine implements AutoCloseable {
    private final Path directory;
    private final Path walPath;
    private final Clock clock;
    private final NavigableMap<String, NavigableMap<Long, Entry>> memTable = new TreeMap<>();
    private final List<SSTable> segments = new ArrayList<>();
    private final AtomicLong sequence = new AtomicLong();
    private final List<Transaction> activeTransactions = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, ReentrantLock> keyLocks = new ConcurrentHashMap<>();
    private WriteAheadLog wal;
    private long segmentSequence;
    private boolean closed;

    public StorageEngine(Path directory, Clock clock) throws IOException {
        this.directory = directory;
        this.walPath = directory.resolve("wal.log");
        this.clock = clock;
        open();
    }

    public StorageEngine(Path directory) throws IOException {
        this(directory, Clock.system());
    }

    public Path directory() {
        return directory;
    }

    public Path walPath() {
        return walPath;
    }

    public void put(String key, String value) {
        put(key, value, 0);
    }

    public void put(String key, String value, long ttlMillis) {
        if (value == null) {
            throw new IllegalArgumentException("value must not be null");
        }
        Entry previous = latestEntry(key);
        long expiresAt = ttlMillis > 0
            ? clock.nowMillis() + ttlMillis
            : previous == null ? Entry.NO_EXPIRY : previous.expiresAt();
        applyCommitted(Entry.put(key, value, expiresAt, 0));
    }

    public String get(String key) {
        return getAt(key, sequence.get(), clock.nowMillis());
    }

    public void delete(String key) {
        long next = nextSequence();
        memTable.remove(key);
        append(Entry.delete(key, next));
    }

    public SortedMap<String, String> scan(String startKey, String endKey) {
        return scanCurrent(startKey, endKey);
    }

    public int count() {
        int total = 0;
        for (String key : allKeys()) {
            Entry latest = latestEntry(key);
            if (latest != null && !latest.deleted()) {
                total++;
            }
        }
        return total;
    }

    public void batchPut(Map<String, String> values) {
        for (Map.Entry<String, String> value : values.entrySet()) {
            put(value.getKey(), value.getValue());
        }
    }

    public Transaction beginTx() {
        Transaction transaction =
            new Transaction(this, new Snapshot(sequence.get(), clock.nowMillis()));
        activeTransactions.add(transaction);
        return transaction;
    }

    public void compact() {
        try {
            List<Entry> flushed = memoryEntries();
            if (!flushed.isEmpty()) {
                long next = ++segmentSequence;
                segments.add(SSTable.write(segmentPath(next), next, flushed));
            }
            memTable.clear();
            wal.reset();
            if (segments.size() > 1) {
                long next = ++segmentSequence;
                SSTable merged = Compactor.compact(segments, directory, next);
                segments.clear();
                segments.add(merged);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public void transfer(String fromKey, String toKey, long delta) {
        if (delta <= 0) {
            throw new IllegalArgumentException("delta must be positive");
        }
        ReentrantLock fromLock = lockFor(fromKey);
        ReentrantLock toLock = lockFor(toKey);
        fromLock.lock();
        toLock.lock();
        try {
            long fromBalance = requireBalance(fromKey);
            if (fromBalance < delta) {
                throw new IllegalStateException("insufficient balance on " + fromKey);
            }
            put(fromKey, Long.toString(fromBalance - delta));
            long toBalance = requireBalance(toKey);
            put(toKey, Long.toString(toBalance + delta));
        } finally {
            toLock.unlock();
            fromLock.unlock();
        }
    }

    public void reopen() {
        try {
            closeWal();
            memTable.clear();
            segments.clear();
            open();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public int segmentCount() {
        return segments.size();
    }

    public int storedVersionCount() {
        int total = 0;
        for (NavigableMap<Long, Entry> versions : memTable.values()) {
            total += versions.size();
        }
        for (SSTable segment : segments) {
            total += segment.entryCount();
        }
        return total;
    }

    @Override
    public void close() {
        try {
            closeWal();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        closed = true;
    }

    String getAt(String key, long readSequence, long readTimeMillis) {
        Entry entry = latestEntryAt(key, readSequence);
        return isVisible(entry, readTimeMillis) ? entry.value() : null;
    }

    Entry latestEntry(String key) {
        return latestEntryAt(key, Long.MAX_VALUE);
    }

    Entry latestEntryAt(String key, long readSequence) {
        Entry best = null;
        NavigableMap<Long, Entry> versions = memTable.get(key);
        if (versions != null) {
            Map.Entry<Long, Entry> candidate = versions.floorEntry(readSequence);
            if (candidate != null) {
                best = candidate.getValue();
            }
        }
        for (SSTable segment : segments) {
            for (Entry entry : segment.entries()) {
                if (!entry.key().equals(key) || entry.sequence() > readSequence) {
                    continue;
                }
                if (best == null || entry.sequence() > best.sequence()) {
                    best = entry;
                }
            }
        }
        return best;
    }

    boolean isVisible(Entry entry, long timeMillis) {
        if (entry == null || entry.deleted()) {
            return false;
        }
        return entry.expiresAt() == Entry.NO_EXPIRY || timeMillis <= entry.expiresAt();
    }

    SortedMap<String, String> scanCurrent(String startKey, String endKey) {
        SortedMap<String, String> result = new TreeMap<>();
        for (String key : allKeys()) {
            if (key.compareTo(startKey) < 0 || key.compareTo(endKey) >= 0) {
                continue;
            }
            Entry latest = latestEntry(key);
            if (latest != null && !latest.deleted()) {
                result.put(key, latest.value());
            }
        }
        return result;
    }

    SortedMap<String, String> scanSnapshot(Snapshot snapshot, String startKey, String endKey) {
        SortedMap<String, String> result = new TreeMap<>();
        for (String key : allKeys()) {
            if (key.compareTo(startKey) < 0 || key.compareTo(endKey) >= 0) {
                continue;
            }
            Entry entry = latestEntryAt(key, snapshot.sequence());
            if (isVisible(entry, snapshot.readTimeMillis())) {
                result.put(key, entry.value());
            }
        }
        return result;
    }

    List<Snapshot> activeSnapshots() {
        List<Snapshot> snapshots = new ArrayList<>();
        for (Transaction transaction : activeTransactions) {
            snapshots.add(transaction.snapshot());
        }
        return snapshots;
    }

    Clock clock() {
        return clock;
    }

    void removeActive(Transaction transaction) {
        activeTransactions.remove(transaction);
    }

    long nextSequence() {
        return sequence.incrementAndGet();
    }

    void applyCommitted(Entry local) {
        long next = nextSequence();
        Entry entry = local.withSequence(next);
        setMemoryEntry(entry);
        append(entry);
    }

    private void open() throws IOException {
        Files.createDirectories(directory);
        closed = false;
        sequence.set(0);
        segmentSequence = 0;
        try (Stream<Path> files = Files.list(directory)) {
            files.filter(Files::isRegularFile)
                .filter(path -> SSTable.parseSegmentSequence(path.getFileName().toString()) >= 0)
                .sorted(Comparator.comparingLong(
                    path -> SSTable.parseSegmentSequence(path.getFileName().toString())))
                .forEach(path -> {
                    try {
                        SSTable table = SSTable.open(path);
                        segments.add(table);
                        segmentSequence = Math.max(segmentSequence, table.segmentSequence());
                        for (Entry entry : table.entries()) {
                            sequence.accumulateAndGet(entry.sequence(), Math::max);
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        }
        wal = new WriteAheadLog(walPath);
        for (Entry entry : wal.replay()) {
            if (entry.deleted()) {
                memTable.remove(entry.key());
            } else {
                setMemoryEntry(entry);
            }
            sequence.accumulateAndGet(entry.sequence(), Math::max);
        }
    }

    private void closeWal() throws IOException {
        if (wal != null) {
            wal.close();
        }
    }

    private void setMemoryEntry(Entry entry) {
        memTable.computeIfAbsent(entry.key(), key -> new TreeMap<>())
            .put(entry.sequence(), entry);
    }

    private void append(Entry entry) {
        try {
            wal.append(entry);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private List<Entry> memoryEntries() {
        List<Entry> entries = new ArrayList<>();
        for (NavigableMap<Long, Entry> versions : memTable.values()) {
            entries.addAll(versions.values());
        }
        return entries;
    }

    private TreeSet<String> allKeys() {
        TreeSet<String> keys = new TreeSet<>(memTable.keySet());
        for (SSTable segment : segments) {
            for (Entry entry : segment.entries()) {
                keys.add(entry.key());
            }
        }
        return keys;
    }

    private Path segmentPath(long segment) {
        return directory.resolve(SSTable.fileName(segment));
    }

    private ReentrantLock lockFor(String key) {
        return keyLocks.computeIfAbsent(key, ignored -> new ReentrantLock());
    }

    private long requireBalance(String key) {
        String value = get(key);
        if (value == null) {
            throw new IllegalStateException("missing account: " + key);
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("invalid balance for " + key + ": " + value, e);
        }
    }
}
