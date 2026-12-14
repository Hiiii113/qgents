package kv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 隐藏验收：转账死锁/回滚、并发压缩写入零丢失、总额守恒。
 */
public final class HiddenConcurrencyTest {
    private static final List<String> failures = new ArrayList<>();
    private static final AtomicBoolean finished = new AtomicBoolean(false);

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("."), "mini-kv-hidden-concurrency-");
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(15_000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (!finished.get()) {
                System.err.println("CONCURRENCY_DEADLOCK_TIMEOUT");
                System.exit(1);
            }
        }, "deadlock-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        try {
            scenario("transfer-rollback", () -> transferRollback(root.resolve("rollback")));
            scenario("concurrent-transfer", () -> concurrentTransfer(root.resolve("transfers")));
            scenario("concurrent-compaction", () -> concurrentCompaction(root.resolve("compaction")));
        } finally {
            finished.set(true);
            watchdog.interrupt();
            deleteRecursively(root);
        }
        if (!failures.isEmpty()) {
            System.out.println("HIDDEN_CONCURRENCY_FAILED");
            for (String failure : failures) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
        System.out.println("HIDDEN_CONCURRENCY_OK");
    }

    private static void transferRollback(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("acctA", "100");
            db.put("acctB", "50");
            try {
                db.transfer("acctA", "missing-account", 10);
                fail("transfer-rollback: transfer to missing account did not throw");
            } catch (IllegalStateException expected) {
                // expected
            }
            check("100".equals(db.get("acctA")),
                "transfer-rollback: failed transfer must roll back source debit");
            check("50".equals(db.get("acctB")),
                "transfer-rollback: failed transfer must leave target unchanged");

            try {
                db.transfer("acctB", "acctA", 1_000);
                fail("transfer-rollback: insufficient transfer did not throw");
            } catch (IllegalStateException expected) {
                // expected
            }
            check("100".equals(db.get("acctA")),
                "transfer-rollback: insufficient transfer leaves source unchanged");
            check("50".equals(db.get("acctB")),
                "transfer-rollback: insufficient transfer leaves target unchanged");
        }
    }

    private static void concurrentTransfer(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            int accounts = 8;
            int operationsPerWorker = 300;
            for (int i = 0; i < accounts; i++) {
                db.put("acct-" + i, "1000");
            }
            CyclicBarrier barrier = new CyclicBarrier(accounts);
            List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());
            AtomicLong successfulTransfers = new AtomicLong();
            Thread[] workers = new Thread[accounts];
            for (int i = 0; i < accounts; i++) {
                final int worker = i;
                workers[i] = new Thread(() -> {
                    try {
                        barrier.await();
                        if (worker == 0) {
                            runTransfers(db, "acct-0", "acct-1", operationsPerWorker,
                                successfulTransfers, true);
                        } else if (worker == 1) {
                            runTransfers(db, "acct-1", "acct-0", operationsPerWorker,
                                successfulTransfers, true);
                        } else {
                            ThreadLocalRandom random = ThreadLocalRandom.current();
                            for (int operation = 0; operation < operationsPerWorker; operation++) {
                                int from = random.nextInt(accounts);
                                int to = random.nextInt(accounts - 1);
                                if (to >= from) {
                                    to++;
                                }
                                try {
                                    db.transfer("acct-" + from, "acct-" + to, 1);
                                    successfulTransfers.incrementAndGet();
                                } catch (IllegalStateException insufficient) {
                                    // account balance can legitimately run low
                                }
                                db.get("acct-" + random.nextInt(accounts));
                                if (operation % 100 == 99) {
                                    db.compact();
                                }
                            }
                        }
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }, "transfer-worker-" + i);
                workers[i].start();
            }
            for (Thread worker : workers) {
                worker.join();
            }
            check(unexpected.isEmpty(),
                "concurrent-transfer: unexpected worker errors " + unexpected);
            check(successfulTransfers.get() >= 2_000L,
                "concurrent-transfer: too few successful transfers " + successfulTransfers.get());

            long total = 0;
            for (int i = 0; i < accounts; i++) {
                String value = db.get("acct-" + i);
                check(value != null, "concurrent-transfer: account acct-" + i + " disappeared");
                if (value != null) {
                    total += Long.parseLong(value);
                }
            }
            check(total == 8_000L,
                "concurrent-transfer: conservation violated, total=" + total);
        }
    }

    private static void runTransfers(
        StorageEngine db, String from, String to, int attempts, AtomicLong successful,
        boolean compactInterleaved) {
        for (int i = 0; i < attempts; i++) {
            try {
                db.transfer(from, to, 1);
                successful.incrementAndGet();
            } catch (IllegalStateException insufficient) {
                // account balance can legitimately run low
            }
            if (compactInterleaved && i % 100 == 99) {
                db.compact();
            }
        }
    }

    private static void concurrentCompaction(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            int putters = 6;
            int putsPerWorker = 250;
            int deleteWorkers = 2;
            int deletesPerWorker = 100;
            int compactors = 2;
            int compactionsPerWorker = 20;

            for (int i = 0; i < deleteWorkers * deletesPerWorker; i++) {
                db.put("del-" + i, "preloaded");
            }

            CountDownLatch start = new CountDownLatch(1);
            List<Throwable> unexpected = Collections.synchronizedList(new ArrayList<>());
            List<Thread> threads = new ArrayList<>();
            for (int worker = 0; worker < putters; worker++) {
                final int writer = worker;
                threads.add(new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < putsPerWorker; i++) {
                            db.put("put-" + writer + "-" + i, "value-" + writer + "-" + i);
                            if (i % 25 == 0) {
                                db.get("put-" + writer + "-" + i);
                            }
                        }
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }, "put-worker-" + worker));
            }
            for (int worker = 0; worker < deleteWorkers; worker++) {
                final int deleter = worker;
                threads.add(new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < deletesPerWorker; i++) {
                            db.delete("del-" + (deleter * deletesPerWorker + i));
                            if (i % 10 == 0) {
                                db.get("del-" + (deleter * deletesPerWorker + i));
                            }
                        }
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }, "delete-worker-" + worker));
            }
            for (int worker = 0; worker < compactors; worker++) {
                threads.add(new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < compactionsPerWorker; i++) {
                            db.compact();
                            Thread.yield();
                        }
                    } catch (Throwable t) {
                        unexpected.add(t);
                    }
                }, "compact-worker-" + worker));
            }
            threads.add(new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 500; i++) {
                        db.scan("put-", "put;");
                        db.count();
                        db.get("put-0-" + (i % putsPerWorker));
                    }
                } catch (Throwable t) {
                    unexpected.add(t);
                }
            }, "reader-worker"));

            for (Thread thread : threads) {
                thread.start();
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join();
            }
            check(unexpected.isEmpty(),
                "concurrent-compaction: unexpected worker errors " + unexpected);

            int missing = 0;
            for (int worker = 0; worker < putters; worker++) {
                for (int i = 0; i < putsPerWorker; i++) {
                    String key = "put-" + worker + "-" + i;
                    String expected = "value-" + worker + "-" + i;
                    if (!expected.equals(db.get(key))) {
                        missing++;
                    }
                }
            }
            check(missing == 0, "concurrent-compaction: lost writes=" + missing);

            int resurrected = 0;
            for (int i = 0; i < deleteWorkers * deletesPerWorker; i++) {
                if (db.get("del-" + i) != null) {
                    resurrected++;
                }
            }
            check(resurrected == 0, "concurrent-compaction: deleted keys resurrected=" + resurrected);
            check(db.count() == putters * putsPerWorker,
                "concurrent-compaction: final count=" + db.count()
                    + " expected=" + (putters * putsPerWorker));
        }
    }

    private static void scenario(String name, ThrowingRunnable body) {
        int before = failures.size();
        try {
            body.run();
        } catch (Throwable t) {
            fail(name + ": scenario threw " + t);
        }
        if (failures.size() == before) {
            System.out.println("EVAL_CRITERION|PASS|" + name + "|");
        } else {
            String summary = String.join("; ", failures.subList(before, failures.size()));
            System.out.println("EVAL_CRITERION|FAIL|" + name + "|" + summary.replace('\n', ' ').replace('\r', ' '));
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            fail(message);
        }
    }

    private static void fail(String message) {
        failures.add(message);
    }

    private static void deleteRecursively(Path directory) throws IOException {
        Exception last = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            try {
                if (!Files.exists(directory)) {
                    return;
                }
                try (var walk = Files.walk(directory)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                        try {
                            Files.deleteIfExists(path);
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
                }
                return;
            } catch (IOException | UncheckedIOException e) {
                last = e;
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted cleaning " + directory, interrupted);
                }
            }
        }
        throw new IOException("failed to clean " + directory, last);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
