package kv;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Objects;

/**
 * 版本化 KV 记录。同一个 key 可以保留多个版本，由 sequence 区分先后。
 *
 * <p>value 为 null 表示删除墓碑；expiresAt 为 {@link #NO_EXPIRY} 表示永不过期。
 */
public final class Entry {
    public static final long NO_EXPIRY = Long.MAX_VALUE;

    private final String key;
    private final String value;
    private final long expiresAt;
    private final long sequence;

    public Entry(String key, String value, long expiresAt, long sequence) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("key must not be empty");
        }
        this.key = key;
        this.value = value;
        this.expiresAt = expiresAt;
        this.sequence = sequence;
    }

    public static Entry put(String key, String value, long expiresAt, long sequence) {
        Objects.requireNonNull(value, "value");
        return new Entry(key, value, expiresAt, sequence);
    }

    public static Entry delete(String key, long sequence) {
        return new Entry(key, null, NO_EXPIRY, sequence);
    }

    public String key() {
        return key;
    }

    public String value() {
        return value;
    }

    public long expiresAt() {
        return expiresAt;
    }

    public long sequence() {
        return sequence;
    }

    public boolean deleted() {
        return value == null;
    }

    public Entry withSequence(long newSequence) {
        return new Entry(key, value, expiresAt, newSequence);
    }

    public void writeTo(DataOutputStream out) throws IOException {
        out.writeUTF(key);
        out.writeBoolean(value != null);
        if (value != null) {
            out.writeUTF(value);
        }
        out.writeLong(expiresAt);
        out.writeLong(sequence);
    }

    public static Entry readFrom(DataInputStream in) throws IOException {
        String key = in.readUTF();
        boolean hasValue = in.readBoolean();
        String value = hasValue ? in.readUTF() : null;
        long expiresAt = in.readLong();
        long sequence = in.readLong();
        return new Entry(key, value, expiresAt, sequence);
    }

    @Override
    public String toString() {
        return "Entry{key='" + key + "', value=" + (deleted() ? "<deleted>" : "'" + value + "'")
            + ", expiresAt=" + expiresAt + ", sequence=" + sequence + "}";
    }
}
