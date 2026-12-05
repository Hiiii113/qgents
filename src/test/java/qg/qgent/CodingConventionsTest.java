package qg.qgent;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * AGENTS.md 里能机械判定的几条：主代码不用 JdbcClient、RowMapper 和手写字段名的 QueryWrapper，
 * Mapper 接口不写注解 SQL；测试不手工初始化 MyBatis 元数据、不 mock JDBC。
 * <p>
 * 测试里的基线是待还的债（pending #12），数字是允许出现的上限，只降不升；还清后从基线删掉。
 */
class CodingConventionsTest {

    private static final Path MAIN = Path.of("src/main/java");
    private static final Path TEST = Path.of("src/test/java");

    private record Ban(String name, Pattern pattern) {}

    private static final List<Ban> MAIN_BANS =
            List.of(
                    new Ban(
                            "手写字段名的 QueryWrapper",
                            Pattern.compile("new (QueryWrapper|UpdateWrapper)")),
                    new Ban("JdbcClient", Pattern.compile("JdbcClient")),
                    new Ban("手写 RowMapper", Pattern.compile("RowMapper")));

    private static final List<Ban> MAPPER_BANS =
            List.of(new Ban("Mapper 注解 SQL", Pattern.compile("@(Select|Update|Insert|Delete)\\(")));

    private static final List<Ban> TEST_BANS =
            List.of(
                    new Ban("TableInfoHelper", Pattern.compile("TableInfoHelper")),
                    new Ban(
                            "JDBC mock",
                            Pattern.compile(
                                    "mock\\((?:DataSource|Connection|PreparedStatement)\\.class")));

    private static final Map<String, Integer> TEST_BASELINE =
            Map.ofEntries(
                    entry("chat/service/MessageServiceDirectTest.java", "TableInfoHelper", 3),
                    entry("chat/service/MessageServiceTest.java", "TableInfoHelper", 5),
                    entry("harness/service/AgentRunServiceTest.java", "TableInfoHelper", 2),
                    entry("memory/service/GroupMemoryExtractionServiceTest.java", "TableInfoHelper", 3),
                    entry("team/service/TeamDisbandServiceTest.java", "TableInfoHelper", 2),
                    entry("team/service/TeamServiceTest.java", "TableInfoHelper", 4),
                    entry("agent/mapper/AgentMapperTest.java", "JDBC mock", 3),
                    entry("mcp/mapper/McpMapperTest.java", "JDBC mock", 6),
                    entry("notification/mapper/NotificationMapperTest.java", "JDBC mock", 3));

    @Test
    void mainSourcesAvoidBannedApis() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : javaFiles(MAIN)) {
            String source = Files.readString(file);
            for (Ban ban : MAIN_BANS) {
                addIfFound(violations, file, source, ban);
            }
            if (file.toString().replace('\\', '/').contains("/mapper/")) {
                for (Ban ban : MAPPER_BANS) {
                    addIfFound(violations, file, source, ban);
                }
            }
        }
        assertThat(violations).as("AGENTS.md 禁止的写法").isEmpty();
    }

    @Test
    void testSourcesStayWithinBaseline() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : javaFiles(TEST)) {
            // 检查器自己就写着这些词，跳过。
            if (file.getFileName().toString().equals("CodingConventionsTest.java")) {
                continue;
            }
            String path = relative(file);
            String source = Files.readString(file);
            for (Ban ban : TEST_BANS) {
                int found = count(source, ban.pattern());
                int allowed = TEST_BASELINE.getOrDefault(path + " | " + ban.name(), 0);
                if (found > allowed) {
                    violations.add(
                            relative(file)
                                    + " "
                                    + ban.name()
                                    + ": "
                                    + found
                                    + " 处，基线 "
                                    + allowed);
                }
            }
        }
        assertThat(violations).as("测试里新增了 AGENTS.md 禁止的写法").isEmpty();
    }

    private static List<Path> javaFiles(Path root) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            return files.filter(path -> path.toString().endsWith(".java")).toList();
        }
    }

    /** 基线按 qg/qgent 之后的路径记录，目录改动时同步改基线。 */
    private static String relative(Path file) {
        String path = file.toString().replace('\\', '/');
        int index = path.indexOf("qg/qgent/");
        return index < 0 ? path : path.substring(index + "qg/qgent/".length());
    }

    private static Map.Entry<String, Integer> entry(String path, String ban, int count) {
        return Map.entry(path + " | " + ban, count);
    }

    private static void addIfFound(List<String> violations, Path file, String source, Ban ban) {
        int found = count(source, ban.pattern());
        if (found > 0) {
            violations.add(file + " " + ban.name() + ": " + found + " 处");
        }
    }

    private static int count(String source, Pattern pattern) {
        return (int) pattern.matcher(source).results().count();
    }
}
