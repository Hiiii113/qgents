package kv;

/**
 * 事务开始时的读视图：可见的最大提交序号，以及快照读取时间（用于 TTL 判断）。
 */
public final class Snapshot {
    private final long sequence;
    private final long readTimeMillis;

    public Snapshot(long sequence, long readTimeMillis) {
        this.sequence = sequence;
        this.readTimeMillis = readTimeMillis;
    }

    public long sequence() {
        return sequence;
    }

    public long readTimeMillis() {
        return readTimeMillis;
    }
}
