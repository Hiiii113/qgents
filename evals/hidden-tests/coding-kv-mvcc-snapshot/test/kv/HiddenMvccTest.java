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
 * 隐藏验收：快照隔离、First-Committer-Wins、事务内 scan 合并与提交原子性。
 */
public final class HiddenMvccTest {
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("."), "mini-kv-hidden-mvcc-");
        try {
            scenario("snapshot-get", () -> snapshotGet(root.resolve("snapshot-get")));
            scenario("snapshot-scan", () -> snapshotScan(root.resolve("snapshot-scan")));
            scenario("put-put-conflict", () -> putPutConflict(root.resolve("put-put")));
            scenario("put-delete-conflict", () -> putDeleteConflict(root.resolve("put-delete")));
            scenario("delete-put-conflict", () -> deletePutConflict(root.resolve("delete-put")));
            scenario("same-value-conflict", () -> sameValueConflict(root.resolve("same-value")));
            scenario("commit-atomicity", () -> commitAtomicity(root.resolve("atomicity")));
            scenario("transaction-local-writes", () -> transactionLocalWrites(root.resolve("local-writes")));
            scenario("multi-snapshot-tombstone",
                () -> multiSnapshotTombstone(root.resolve("multi-snapshot-tombstone")));
        } finally {
            deleteRecursively(root);
        }
        if (!failures.isEmpty()) {
            System.out.println("HIDDEN_MVCC_FAILED");
            for (String failure : failures) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
        System.out.println("HIDDEN_MVCC_OK");
    }

    private static void snapshotGet(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("account", "v0");
        db.put("gone", "g0");
        db.compact();

        Transaction first = db.beginTx();
        Transaction second = db.beginTx();
        second.put("account", "v2");
        second.delete("gone");
        second.put("added", "a2");
        second.commit();
        db.compact();

        check("v0".equals(first.get("account")), "snapshot-get: must not read committed update");
        check("g0".equals(first.get("gone")), "snapshot-get: must still read key deleted after snapshot");
        check(first.get("added") == null, "snapshot-get: must not see key inserted after snapshot");
        check("v2".equals(db.get("account")), "snapshot-get: current reader sees new value");
        check(db.get("gone") == null, "snapshot-get: current reader sees delete");
        check("a2".equals(db.get("added")), "snapshot-get: current reader sees inserted key");
        first.rollback();
        db.close();
    }

    private static void snapshotScan(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("a", "1");
        db.put("b", "2");
        db.put("c", "3");

        Transaction first = db.beginTx();
        Transaction second = db.beginTx();
        second.put("b", "22");
        second.delete("c");
        second.put("d", "4");
        second.commit();

        first.put("b", "2x");
        first.put("b0", "local");
        first.delete("a");

        SortedMap<String, String> range = first.scan("a", "e");
        check(new ArrayList<>(range.keySet()).equals(List.of("b", "b0", "c")),
            "snapshot-scan: expected keys [b, b0, c] but got " + range.keySet());
        check("2x".equals(range.get("b")), "snapshot-scan: local overwrite must win");
        check("local".equals(range.get("b0")), "snapshot-scan: local-only key must be present");
        check("3".equals(range.get("c")), "snapshot-scan: snapshot value must survive later delete");
        check(!range.containsKey("a"), "snapshot-scan: local delete must hide snapshot key");
        check(!range.containsKey("d"), "snapshot-scan: later inserted key must be invisible");

        SortedMap<String, String> rightOpen = first.scan("b", "b0");
        check(new ArrayList<>(rightOpen.keySet()).equals(List.of("b")),
            "snapshot-scan: right boundary must be exclusive, got " + rightOpen.keySet());
        SortedMap<String, String> leftClosed = first.scan("b0", "c");
        check(new ArrayList<>(leftClosed.keySet()).equals(List.of("b0")),
            "snapshot-scan: left boundary must be inclusive, got " + leftClosed.keySet());
        first.rollback();

        check("1".equals(db.get("a")), "snapshot-scan: rollback leaves snapshot key unchanged");
        check("22".equals(db.get("b")), "snapshot-scan: rollback leaves committed update unchanged");
        check(db.get("c") == null, "snapshot-scan: rollback leaves committed delete unchanged");
        check("4".equals(db.get("d")), "snapshot-scan: rollback leaves committed insert unchanged");
        check(db.get("b0") == null, "snapshot-scan: rollback leaves local-only key absent");
        db.close();
    }

    private static void putPutConflict(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("pp", "base");
        Transaction first = db.beginTx();
        Transaction second = db.beginTx();
        first.put("pp", "first");
        second.put("pp", "second");
        second.commit();
        expectConflict(first, "put-put-conflict: later PUT/PUT must conflict");
        check("second".equals(db.get("pp")), "put-put-conflict: first committer value must remain");
        first.close();
        db.close();
    }

    private static void putDeleteConflict(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("pd", "base");
        Transaction first = db.beginTx();
        Transaction second = db.beginTx();
        first.put("pd", "first");
        second.delete("pd");
        second.commit();
        expectConflict(first, "put-delete-conflict: later PUT/DELETE must conflict");
        check(db.get("pd") == null, "put-delete-conflict: committed delete must remain");
        first.close();
        db.close();
    }

    private static void deletePutConflict(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("dp", "base");
        Transaction first = db.beginTx();
        Transaction second = db.beginTx();
        first.delete("dp");
        second.put("dp", "base");
        second.commit();
        expectConflict(first, "delete-put-conflict: later DELETE/PUT must conflict");
        check("base".equals(db.get("dp")), "delete-put-conflict: first committer value must remain");
        first.close();
        db.close();
    }

    private static void sameValueConflict(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("same", "v");
        Transaction first = db.beginTx();
        Transaction second = db.beginTx();
        first.put("same", "v");
        second.put("same", "v");
        second.commit();
        expectConflict(first, "same-value-conflict: same-value PUT/PUT must still conflict");
        check("v".equals(db.get("same")), "same-value-conflict: committed value must remain");
        first.close();
        db.close();
    }

    private static void commitAtomicity(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("a1", "base");
        db.put("b1", "base");
        Transaction first = db.beginTx();
        Transaction second = db.beginTx();
        first.put("b1", "txn-b");
        first.put("a1", "txn-a");
        second.put("a1", "other");
        second.commit();
        expectConflict(first, "commit-atomicity: conflict on later write must abort transaction");
        check("base".equals(db.get("b1")), "commit-atomicity: earlier write must not leak");
        check("other".equals(db.get("a1")), "commit-atomicity: first committer value must remain");
        first.close();
        db.close();
    }

    private static void multiSnapshotTombstone(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("k", "v1");
            db.compact();

            try (Transaction beforeDelete = db.beginTx()) {
                db.delete("k");
                try (Transaction afterDelete = db.beginTx()) {
                    db.put("k", "v3");
                    db.compact();

                    check("v1".equals(beforeDelete.get("k")),
                        "multi-snapshot-tombstone: older snapshot must read value before delete");
                    check(afterDelete.get("k") == null,
                        "multi-snapshot-tombstone: newer snapshot must keep delete barrier");
                    check(!afterDelete.scan("a", "z").containsKey("k"),
                        "multi-snapshot-tombstone: newer snapshot scan must keep absence barrier");
                    check("v1".equals(beforeDelete.scan("a", "z").get("k")),
                        "multi-snapshot-tombstone: older snapshot scan must keep value");
                    check("v3".equals(db.get("k")),
                        "multi-snapshot-tombstone: current reader must see latest value");
                    check(db.storedVersionCount() >= 2,
                        "multi-snapshot-tombstone: snapshot histories plus latest must be retained, stored="
                            + db.storedVersionCount());

                    beforeDelete.rollback();
                    db.compact();
                    check(afterDelete.get("k") == null,
                        "multi-snapshot-tombstone: delete barrier must survive first snapshot close");
                    check(db.get("k").equals("v3"),
                        "multi-snapshot-tombstone: current value after first close");
                }
                db.compact();
                check(db.get("k").equals("v3"),
                    "multi-snapshot-tombstone: current value after all snapshots close");
                check(db.storedVersionCount() == 1,
                    "multi-snapshot-tombstone: all snapshots closed reclaims history, stored="
                        + db.storedVersionCount());
            }
        }
    }

    private static void transactionLocalWrites(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("local", "v1");
        Transaction tx = db.beginTx();
        tx.put("local", "v2");
        check("v2".equals(tx.get("local")), "transaction-local: local put must be visible inside tx");
        tx.delete("local");
        check(tx.get("local") == null, "transaction-local: local delete must be visible inside tx");
        tx.put("new-key", "n1");
        check("n1".equals(tx.get("new-key")), "transaction-local: local-only key must be read inside tx");
        tx.rollback();
        check("v1".equals(db.get("local")), "transaction-local: rollback restores committed value");
        check(db.get("new-key") == null, "transaction-local: rollback drops local-only key");
        db.close();
    }

    private static void expectConflict(Transaction transaction, String message) {
        try {
            transaction.commit();
            fail(message + " (commit returned normally)");
        } catch (ConflictException expected) {
            // expected
        } catch (Throwable t) {
            fail(message + " (threw " + t + " instead of ConflictException)");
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
