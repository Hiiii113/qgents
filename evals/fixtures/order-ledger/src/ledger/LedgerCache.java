package ledger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 月报文本的进程内缓存。
 */
public final class LedgerCache {
    private final Map<String, String> entries = new ConcurrentHashMap<>();

    public String key(String... parts) {
        return String.join("", parts);
    }

    public String get(String... parts) {
        return entries.get(key(parts));
    }

    public void put(String value, String... parts) {
        entries.put(key(parts), value);
    }

    public String getOrCompute(Supplier<String> loader, String... parts) {
        String cached = entries.get(key(parts));
        if (cached != null) {
            return cached;
        }
        String computed = loader.get();
        entries.put(key(parts), computed);
        return computed;
    }

    public void clear() {
        entries.clear();
    }
}
