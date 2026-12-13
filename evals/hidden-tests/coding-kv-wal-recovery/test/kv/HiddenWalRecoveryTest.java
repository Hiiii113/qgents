package kv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.SortedMap;

/**
 * 隐藏验收：WAL 尾部半写/校验失败恢复、墓碑持久化、压缩优先级。
 */
public final class HiddenWalRecoveryTest {
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Path.of("."), "mini-kv-hidden-wal-");
        try {
            scenario("truncated-tail", () -> truncatedTail(root.resolve("truncated")));
            scenario("partial-header", () -> partialHeader(root.resolve("partial-header")));
            scenario("negative-length", () -> malformedLength(root.resolve("negative-length"), -5));
            scenario("zero-length", () -> malformedLength(root.resolve("zero-length"), 0));
            scenario("oversized-length", () -> malformedLength(root.resolve("oversized-length"), 1_000_000));
            scenario("corrupted-tail", () -> corruptedTail(root.resolve("corrupted")));
            scenario("crc-only-corruption", () -> crcOnlyCorruption(root.resolve("crc-only")));
            scenario("delete-persisted-key", () -> deletePersistedKey(root.resolve("delete-persisted")));
            scenario("newer-value-wins", () -> newerValueWins(root.resolve("newer-wins")));
            scenario("multi-segment-delete", () -> multiSegmentDelete(root.resolve("multi-delete")));
        } finally {
            deleteRecursively(root);
        }
        if (!failures.isEmpty()) {
            System.out.println("HIDDEN_WAL_RECOVERY_FAILED");
            for (String failure : failures) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
        System.out.println("HIDDEN_WAL_RECOVERY_OK");
    }

    private static void truncatedTail(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("alpha", "one");
        db.put("beta", "two");
        db.close();

        Path wal = directory.resolve("wal.log");
        check(Files.size(wal) > 3, "truncated-tail: WAL should contain frames");
        truncate(wal, 3);

        StorageEngine reopened;
        try {
            reopened = new StorageEngine(directory, clock);
        } catch (Throwable t) {
            fail("truncated-tail: reopen after partial frame threw " + t);
            return;
        }
        check("one".equals(reopened.get("alpha")), "truncated-tail: committed prefix must survive");
        check(reopened.get("beta") == null, "truncated-tail: incomplete frame must be discarded");

        reopened.put("gamma", "three");
        reopened.close();
        StorageEngine again = new StorageEngine(directory, clock);
        check("one".equals(again.get("alpha")), "truncated-tail: prefix survives second reopen");
        check("three".equals(again.get("gamma")), "truncated-tail: append after truncation survives");
        check(again.get("beta") == null, "truncated-tail: discarded record must not return");
        again.close();
    }

    private static void partialHeader(Path root) throws Exception {
        for (int extra = 1; extra <= 7; extra++) {
            Path directory = root.resolve("bytes-" + extra);
            Clock.Manual clock = new Clock.Manual(1_000L);
            try (StorageEngine db = new StorageEngine(directory, clock)) {
                db.put("alpha", "one");
            }
            Files.write(directory.resolve("wal.log"), new byte[extra],
                StandardOpenOption.APPEND);
            try (StorageEngine reopened = new StorageEngine(directory, clock)) {
                check("one".equals(reopened.get("alpha")),
                    "partial-header(" + extra + "B): committed record must survive");
                reopened.put("beta", "two");
            } catch (Throwable t) {
                fail("partial-header(" + extra + "B): reopen threw " + t);
                continue;
            }
            try (StorageEngine again = new StorageEngine(directory, clock)) {
                check("one".equals(again.get("alpha")),
                    "partial-header(" + extra + "B): prefix survives second reopen");
                check("two".equals(again.get("beta")),
                    "partial-header(" + extra + "B): append after partial header survives");
            }
        }
    }

    private static void malformedLength(Path directory, int length) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("alpha", "one");
        }
        byte[] header = ByteBuffer.allocate(8).putInt(length).putInt(0).array();
        Files.write(directory.resolve("wal.log"), header, StandardOpenOption.APPEND);
        try (StorageEngine reopened = new StorageEngine(directory, clock)) {
            check("one".equals(reopened.get("alpha")),
                "malformed-length(" + length + "): committed record must survive");
            reopened.put("beta", "two");
        } catch (Throwable t) {
            fail("malformed-length(" + length + "): reopen threw " + t);
            return;
        }
        try (StorageEngine again = new StorageEngine(directory, clock)) {
            check("one".equals(again.get("alpha")),
                "malformed-length(" + length + "): prefix survives second reopen");
            check("two".equals(again.get("beta")),
                "malformed-length(" + length + "): append after invalid length survives");
        }
    }

    private static void crcOnlyCorruption(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        try (StorageEngine db = new StorageEngine(directory, clock)) {
            db.put("stable", "one");
            db.put("damaged", "two");
        }
        Path wal = directory.resolve("wal.log");
        byte[] bytes = Files.readAllBytes(wal);
        int position = 0;
        int lastFrame = -1;
        while (position + 8 <= bytes.length) {
            lastFrame = position;
            int length = ByteBuffer.wrap(bytes, position, 4).getInt();
            position += 8 + length;
        }
        check(lastFrame >= 0, "crc-only: WAL must contain frames");
        if (lastFrame < 0) {
            return;
        }
        bytes[lastFrame + 4] = (byte) (bytes[lastFrame + 4] ^ 0x01);
        Files.write(wal, bytes);

        try (StorageEngine reopened = new StorageEngine(directory, clock)) {
            check("one".equals(reopened.get("stable")),
                "crc-only: earlier record must survive checksum mismatch");
            check(reopened.get("damaged") == null,
                "crc-only: frame with bad CRC must be discarded");
            reopened.put("after", "ok");
        } catch (Throwable t) {
            fail("crc-only: reopen threw " + t);
            return;
        }
        try (StorageEngine again = new StorageEngine(directory, clock)) {
            check("ok".equals(again.get("after")), "crc-only: append after corruption survives");
            check(again.get("damaged") == null, "crc-only: damaged record stays discarded");
        }
    }

    private static void corruptedTail(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("stable", "one");
        db.put("damaged", "two");
        db.close();

        Path wal = directory.resolve("wal.log");
        byte[] bytes = Files.readAllBytes(wal);
        check(bytes.length > 0, "corrupted-tail: WAL should not be empty");
        bytes[bytes.length - 1] = (byte) (bytes[bytes.length - 1] ^ 0x01);
        Files.write(wal, bytes);

        StorageEngine reopened;
        try {
            reopened = new StorageEngine(directory, clock);
        } catch (Throwable t) {
            fail("corrupted-tail: reopen after CRC mismatch threw " + t);
            return;
        }
        check("one".equals(reopened.get("stable")), "corrupted-tail: earlier record must survive");
        check(reopened.get("damaged") == null, "corrupted-tail: corrupted final record must be dropped");
        check(!reopened.scan("a", "z").containsKey("damaged"),
            "corrupted-tail: corrupted record must not appear in scan");

        reopened.put("after", "ok");
        reopened.close();
        StorageEngine again = new StorageEngine(directory, clock);
        check("one".equals(again.get("stable")), "corrupted-tail: stable value after append");
        check("ok".equals(again.get("after")), "corrupted-tail: new append survives");
        check(again.get("damaged") == null, "corrupted-tail: damaged value stays discarded");
        again.close();
    }

    private static void deletePersistedKey(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("keep", "K");
        db.put("gone", "old");
        db.compact();
        check("old".equals(db.get("gone")), "delete-persisted: precondition value");

        db.delete("gone");
        check(db.get("gone") == null, "delete-persisted: delete must shadow segment value");
        db.close();

        StorageEngine reopened = new StorageEngine(directory, clock);
        check("K".equals(reopened.get("keep")), "delete-persisted: unrelated key survives reopen");
        check(reopened.get("gone") == null, "delete-persisted: tombstone survives WAL replay");

        reopened.compact();
        check(reopened.get("gone") == null, "delete-persisted: absent after compaction");
        check("K".equals(reopened.get("keep")), "delete-persisted: unrelated key after compaction");
        reopened.close();

        StorageEngine afterCompact = new StorageEngine(directory, clock);
        check(afterCompact.get("gone") == null,
            "delete-persisted: absent after compaction plus reopen");
        check("K".equals(afterCompact.get("keep")),
            "delete-persisted: unrelated key after compaction plus reopen");
        afterCompact.close();
    }

    private static void newerValueWins(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("price", "100");
        db.compact();
        db.put("price", "250");
        db.compact();
        check("250".equals(db.get("price")), "newer-value: latest update wins after compaction");
        db.close();

        StorageEngine reopened = new StorageEngine(directory, clock);
        check("250".equals(reopened.get("price")), "newer-value: latest update wins after reopen");
        reopened.compact();
        check("250".equals(reopened.get("price")), "newer-value: latest update wins after re-compaction");
        reopened.close();
    }

    private static void multiSegmentDelete(Path directory) throws Exception {
        Clock.Manual clock = new Clock.Manual(1_000L);
        StorageEngine db = new StorageEngine(directory, clock);
        db.put("m", "1");
        db.compact();
        db.put("m", "2");
        db.compact();
        check("2".equals(db.get("m")), "multi-delete: second write wins before delete");

        db.delete("m");
        db.compact();
        check(db.get("m") == null, "multi-delete: tombstone must survive multi-segment compaction");
        SortedMap<String, String> range = db.scan("a", "z");
        check(!range.containsKey("m"), "multi-delete: deleted key must not reappear in scan");
        db.close();

        StorageEngine reopened = new StorageEngine(directory, clock);
        check(reopened.get("m") == null, "multi-delete: deleted key must stay absent after reopen");
        check(!reopened.scan("a", "z").containsKey("m"),
            "multi-delete: deleted key must not reappear in scan after reopen");
        reopened.close();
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

    private static void truncate(Path file, int bytesToRemove) throws IOException {
        byte[] data = Files.readAllBytes(file);
        int newLength = Math.max(0, data.length - bytesToRemove);
        Files.write(file, Arrays.copyOf(data, newLength));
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
