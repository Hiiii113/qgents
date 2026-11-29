package kv;

/**
 * 可注入的毫秒时钟，便于测试 TTL 与快照读取时间。
 */
public interface Clock {
    long nowMillis();

    /**
     * 以启动时刻的 epoch 为锚点、基于 nanoTime elapsed 推进的单调时钟，避免系统时间回拨影响 TTL。
     */
    static Clock system() {
        long epochMillis = System.currentTimeMillis();
        long startNanos = System.nanoTime();
        return () -> epochMillis + (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /**
     * 手动推进的测试时钟，线程安全。
     */
    final class Manual implements Clock {
        private long now;

        public Manual(long startMillis) {
            this.now = startMillis;
        }

        @Override
        public synchronized long nowMillis() {
            return now;
        }

        public synchronized void advance(long millis) {
            if (millis < 0) {
                throw new IllegalArgumentException("cannot move clock backwards");
            }
            now += millis;
        }

        public synchronized void setTo(long millis) {
            if (millis < now) {
                throw new IllegalArgumentException("cannot move clock backwards");
            }
            now = millis;
        }
    }
}
