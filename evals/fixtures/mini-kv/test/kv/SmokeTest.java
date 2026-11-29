package kv;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.SortedMap;

/**
 * 仓库内可见的冒烟测试：只覆盖单线程 happy path。
 */
public final class SmokeTest {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory(Path.of("."), "mini-kv-smoke-");
        try {
            Clock.Manual clock = new Clock.Manual(1_000L);
            try (StorageEngine db = new StorageEngine(directory, clock)) {
                db.put("user:1", "alice");
                db.put("user:2", "bob");
                assertEquals("alice", db.get("user:1"), "basic put/get");
                db.put("user:1", "alice-v2");
                assertEquals("alice-v2", db.get("user:1"), "overwrite");

                SortedMap<String, String> users = db.scan("user:", "user;");
                assertEquals("alice-v2", users.get("user:1"), "scan first key");
                assertEquals("bob", users.get("user:2"), "scan second key");

                db.delete("user:2");
                assertNull(db.get("user:2"), "delete");
                db.put("user:3", "carol");
                db.compact();
                assertEquals("alice-v2", db.get("user:1"), "read after compact");

                try (Transaction transaction = db.beginTx()) {
                    transaction.put("user:4", "dave");
                    transaction.commit();
                }
                assertEquals("dave", db.get("user:4"), "committed transaction");

                try (Transaction rolledBack = db.beginTx()) {
                    rolledBack.put("user:5", "eve");
                    rolledBack.rollback();
                }
                assertNull(db.get("user:5"), "rolled back transaction");

                db.put("acct:a", "100");
                db.put("acct:b", "50");
                db.transfer("acct:a", "acct:b", 25);
                assertEquals("75", db.get("acct:a"), "transfer source");
                assertEquals("75", db.get("acct:b"), "transfer target");

                db.close();
                try (StorageEngine reopened = new StorageEngine(directory, clock)) {
                    assertEquals("alice-v2", reopened.get("user:1"), "reopen user:1");
                    assertNull(reopened.get("user:2"), "reopen deleted key");
                    assertEquals("dave", reopened.get("user:4"), "reopen transaction");
                    assertEquals("75", reopened.get("acct:a"), "reopen transfer");
                }
            }
            System.out.println("SMOKE_OK");
        } finally {
            deleteRecursively(directory);
        }
    }

    private static void assertEquals(String expected, String actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }

    private static void assertNull(String actual, String label) {
        if (actual != null) {
            throw new AssertionError(label + ": expected null but got " + actual);
        }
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
}
