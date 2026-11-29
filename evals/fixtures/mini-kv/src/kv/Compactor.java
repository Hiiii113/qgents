package kv;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 多段 SSTable 归并压缩。
 */
public final class Compactor {
    private Compactor() {}

    public static SSTable compact(List<SSTable> inputs, Path directory, long outputSequence)
        throws IOException {
        Map<String, Entry> merged = new TreeMap<>();
        for (SSTable table : inputs) {
            for (Entry entry : table.entries()) {
                if (entry.deleted()) {
                    continue;
                }
                merged.putIfAbsent(entry.key(), entry);
            }
        }
        List<Entry> entries = new ArrayList<>(merged.values());
        Path output = directory.resolve(SSTable.fileName(outputSequence));
        SSTable table = SSTable.write(output, outputSequence, entries);
        for (SSTable input : inputs) {
            if (!input.file().equals(output)) {
                Files.deleteIfExists(input.file());
            }
        }
        return table;
    }
}
