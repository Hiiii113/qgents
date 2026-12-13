package ledger;

import java.util.List;

/**
 * 隐藏验收测试：覆盖引号内逗号、转义双引号与末尾空字段。
 */
public final class HiddenCsvParserTest {
    private static int failedCount = 0;

    public static void main(String[] args) {
        scenario("quoted_comma", () -> assertEquals(
            List.of("a", "b,c", "d"),
            TextParser.parseCsvLine("a,\"b,c\",d"),
            "quoted comma"));
        scenario("escaped_quote", () -> assertEquals(
            List.of("say \"hi\"", "ok"),
            TextParser.parseCsvLine("\"say \"\"hi\"\"\",ok"),
            "escaped quote"));
        scenario("trailing_empty_fields", () -> assertEquals(
            List.of("x", "", ""),
            TextParser.parseCsvLine("x,,"),
            "trailing empty fields"));
        scenario("empty_line", () -> assertEquals(
            List.of(),
            TextParser.parseCsvLine(""),
            "empty line"));
        if (failedCount > 0) {
            System.out.println("HIDDEN_CSV_FAILED");
            System.exit(1);
        }
        System.out.println("HIDDEN_CSV_OK");
    }

    private static void scenario(String id, Runnable body) {
        try {
            body.run();
            System.out.println("EVAL_CRITERION|PASS|" + id + "|");
        } catch (Throwable t) {
            failedCount++;
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            System.out.println("EVAL_CRITERION|FAIL|" + id + "|" + msg.replace('\n', ' ').replace('\r', ' '));
        }
    }

    private static void assertEquals(List<String> expected, List<String> actual, String label) {
        if (!expected.equals(actual)) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }
}
