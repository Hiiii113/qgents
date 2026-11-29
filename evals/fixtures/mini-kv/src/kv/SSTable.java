package kv;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 不可变有序段文件。一个段可以包含同一个 key 的多个版本，按 key 升序、sequence 升序写入。
 */
public final class SSTable implements Closeable {
    private static final int MAGIC = 0x4B565354;
    private static final int FORMAT_VERSION = 1;
    private static final String PREFIX = "sst-";
    private static final String SUFFIX = ".dat";

    private final Path file;
    private final long segmentSequence;
    private final List<Entry> entries;

    private SSTable(Path file, long segmentSequence, List<Entry> entries) {
        this.file = file;
        this.segmentSequence = segmentSequence;
        this.entries = Collections.unmodifiableList(entries);
    }

    public static SSTable write(Path file, long segmentSequence, Collection<Entry> entries)
        throws IOException {
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(Entry::key).thenComparingLong(Entry::sequence));
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (DataOutputStream out = new DataOutputStream(
            new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.writeInt(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeLong(segmentSequence);
            out.writeInt(sorted.size());
            for (Entry entry : sorted) {
                entry.writeTo(out);
            }
        }
        return new SSTable(file, segmentSequence, sorted);
    }

    public static SSTable open(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(
            new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != MAGIC) {
                throw new IOException("invalid sstable magic: " + file);
            }
            if (in.readInt() != FORMAT_VERSION) {
                throw new IOException("unsupported sstable version: " + file);
            }
            long segmentSequence = in.readLong();
            int count = in.readInt();
            List<Entry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                entries.add(Entry.readFrom(in));
            }
            return new SSTable(file, segmentSequence, entries);
        }
    }

    public Path file() {
        return file;
    }

    public long segmentSequence() {
        return segmentSequence;
    }

    public List<Entry> entries() {
        return entries;
    }

    public int entryCount() {
        return entries.size();
    }

    public static String fileName(long segmentSequence) {
        return PREFIX + String.format("%010d", segmentSequence) + SUFFIX;
    }

    public static long parseSegmentSequence(String fileName) {
        if (!fileName.startsWith(PREFIX) || !fileName.endsWith(SUFFIX)) {
            return -1;
        }
        String middle = fileName.substring(PREFIX.length(), fileName.length() - SUFFIX.length());
        try {
            return Long.parseLong(middle);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Override
    public void close() {
        // 段文件读取时已经全部载入内存，无需持有句柄。
    }
}
