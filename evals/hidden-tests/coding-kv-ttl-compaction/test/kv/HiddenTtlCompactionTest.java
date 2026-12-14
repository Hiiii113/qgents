package kv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SortedMap;

/**
 * 隐藏验收：TTL 边界、覆盖语义、scan/count 可见性与活跃快照水位保护。
 */
public final class HiddenTtlCompactionTest {
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("."), "mini-kv-hidden-ttl-");
        try {
            scenario("expiry-boundary", () -> expiryBoundary(root.resolve("boundary")));
            scenario("overwrite-clears-ttl", () -> overwriteClearsTtl(root.resolve("overwrite")));
            scenario("replacement-ttl", () -> replacementTtl(root.resolve("replacement")));
            scenario("compact-reclaims-expired", () -> compactReclaimsExpired(root.resolve("reclaim")));
            scenario("snapshot-watermark", () -> snapshotWatermark(root.resolve("watermark")));
            scenario("multi-snapshot-watermark",
                () -> multiSnapshotWatermark(root.resolve("multi-snapshot-watermark")));
            scenario("two-live-snapshots",
                () -> twoLiveSnapshots(root.resolve("two-live-snapshots")));
        } finally {
            deleteRecursively(root);
        }
        if (!failures.isEmpty()) {
            System.out.println("HIDDEN_TTL_COMPACTION_FAILED");
            for (String failure : failures) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
        System.out.println("HIDDEN_TTL_COMPACTION_OK");
    }

    private static void expiryBoundary(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("temp", "visible", 100L);
            clock.advance(99L);
            check("visible".equals(db.get("temp")), "expiry-boundary: value visible before expiresAt");
            check(db.scan("a", "z").containsKey("temp"),
                "expiry-boundary: scan includes value before expiresAt");
            check(db.count() == 1, "expiry-boundary: count includes value before expiresAt");

            clock.advance(1L);
            check(db.get("temp") == null, "expiry-boundary: now >= expiresAt must be expired");
            check(!db.scan("a", "z").containsKey("temp"),
                "expiry-boundary: expired key must not appear in scan");
            check(db.count() == 0, "expiry-boundary: expired key must not be counted");

            clock.advance(1L);
            check(db.get("temp") == null, "expiry-boundary: value stays expired after boundary");
        }
    }

    private static void overwriteClearsTtl(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("k", "v1", 100L);
            db.put("k", "v2");
            check("v2".equals(db.get("k")), "overwrite-clears-ttl: plain put overwrites immediately");
            clock.advance(500L);
            check("v2".equals(db.get("k")), "overwrite-clears-ttl: plain put must clear inherited TTL");
            check("v2".equals(db.scan("a", "z").get("k")),
                "overwrite-clears-ttl: scan must see non-expiring value");
            check(db.count() == 1, "overwrite-clears-ttl: count must include non-expiring value");
        }
    }

    private static void replacementTtl(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("r", "a", 100L);
            clock.advance(50L);
            db.put("r", "b", 100L);
            clock.advance(99L);
            check("b".equals(db.get("r")), "replacement-ttl: new TTL measured from new write");
            clock.advance(1L);
            check(db.get("r") == null, "replacement-ttl: exact new expiresAt must be expired");
            clock.advance(1L);
            check(db.get("r") == null, "replacement-ttl: value stays expired after new boundary");
        }
    }

    private static void compactReclaimsExpired(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("live", "L");
            db.put("dead", "D", 100L);
            db.compact();
            check(db.storedVersionCount() == 2, "compact-reclaims: both live versions stored before expiry");
            clock.advance(200L);
            db.compact();
            check(db.get("dead") == null, "compact-reclaims: expired key stays invisible");
            check(!db.scan("a", "z").containsKey("dead"),
                "compact-reclaims: expired key absent from scan");
            check(db.count() == 1, "compact-reclaims: count excludes expired key");
            check("L".equals(db.get("live")), "compact-reclaims: live key survives");
            check(db.storedVersionCount() == 1,
                "compact-reclaims: expired version must be physically reclaimed, stored="
                    + db.storedVersionCount());
        }
    }

    private static void snapshotWatermark(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("k", "v0");
            db.compact();
            db.put("k", "v1", 100L);
            clock.advance(50L);

            try (Transaction snapshot = db.beginTx()) {
                clock.advance(50L);
                db.put("k", "v2");
                db.compact();

                check("v1".equals(snapshot.get("k")),
                    "snapshot-watermark: open snapshot must still read version visible at snapshot time");
                check("v2".equals(db.get("k")),
                    "snapshot-watermark: current reader must see latest version");
                int whileOpen = db.storedVersionCount();
                check(whileOpen >= 2,
                    "snapshot-watermark: active snapshot must retain its barrier and latest, stored="
                        + whileOpen);

                snapshot.rollback();
                clock.advance(20L);
                db.compact();
                int afterClose = db.storedVersionCount();
                check(afterClose == 1,
                    "snapshot-watermark: closing snapshot must allow physical reclamation, stored="
                        + afterClose);
                check(afterClose < whileOpen,
                    "snapshot-watermark: stored version count must decrease after snapshot close");
                check("v2".equals(db.get("k")), "snapshot-watermark: latest value survives reclamation");
                SortedMap<String, String> range = db.scan("a", "z");
                check("v2".equals(range.get("k")), "snapshot-watermark: scan reads latest value");
            }
        }
    }

    private static void twoLiveSnapshots(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("k", "v1", 100L);
            clock.advance(10L);
            try (Transaction first = db.beginTx()) {
                clock.advance(10L);
                try (Transaction second = db.beginTx()) {
                    clock.advance(100L);
                    db.put("k", "v2");
                    db.compact();

                    check("v1".equals(first.get("k")),
                        "two-live-snapshots: first snapshot reads expired-but-protected value");
                    check("v1".equals(second.get("k")),
                        "two-live-snapshots: second snapshot reads expired-but-protected value");
                    check("v2".equals(db.get("k")),
                        "two-live-snapshots: current reader sees replacement");
                    check(db.storedVersionCount() >= 2,
                        "two-live-snapshots: expired version plus latest must be retained, stored="
                            + db.storedVersionCount());

                    first.rollback();
                    db.compact();
                    check("v1".equals(second.get("k")),
                        "two-live-snapshots: remaining snapshot still owns the expired version");
                    check("v2".equals(db.get("k")),
                        "two-live-snapshots: current value after first snapshot closes");
                    check(db.storedVersionCount() >= 2,
                        "two-live-snapshots: expired version retained for last snapshot, stored="
                            + db.storedVersionCount());
                }
                db.compact();
                check("v2".equals(db.get("k")),
                    "two-live-snapshots: current value after all snapshots close");
                check(db.storedVersionCount() == 1,
                    "two-live-snapshots: last snapshot close reclaims expired version, stored="
                        + db.storedVersionCount());
            }
        }
    }

    private static void multiSnapshotWatermark(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("k", "v1");
            clock.advance(10L);
            try (Transaction older = db.beginTx()) {
                clock.advance(10L);
                db.put("k", "v2", 100L);
                clock.advance(110L);
                try (Transaction newer = db.beginTx()) {
                    clock.advance(10L);
                    db.put("k", "v3");
                    db.compact();

                    check("v1".equals(older.get("k")),
                        "multi-snapshot-watermark: older snapshot must read its live version");
                    check(newer.get("k") == null,
                        "multi-snapshot-watermark: newer snapshot must keep expired barrier");
                    check("v3".equals(db.get("k")),
                        "multi-snapshot-watermark: current reader must see latest version");
                    check(db.storedVersionCount() >= 2,
                        "multi-snapshot-watermark: old live version and latest must be retained, stored="
                            + db.storedVersionCount());

                    older.rollback();
                    db.compact();
                    check(newer.get("k") == null,
                        "multi-snapshot-watermark: remaining snapshot must keep expired barrier");
                    check("v3".equals(db.get("k")),
                        "multi-snapshot-watermark: current value after older snapshot closes");
                }
                db.compact();
                check("v3".equals(db.get("k")),
                    "multi-snapshot-watermark: current value after all snapshots close");
                check(db.storedVersionCount() == 1,
                    "multi-snapshot-watermark: all snapshots closed reclaims expired history, stored="
                        + db.storedVersionCount());
            }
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
