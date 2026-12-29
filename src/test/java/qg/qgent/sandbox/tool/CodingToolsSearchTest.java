package qg.qgent.sandbox.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.execution.handler.FileEditTool;
import qg.qgent.sandbox.execution.handler.FileReadTool;
import qg.qgent.sandbox.execution.handler.FileSearchTool;
import qg.qgent.sandbox.execution.handler.FileWriteTool;
import qg.qgent.sandbox.execution.handler.RepositoryFileResolver;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.service.SandboxFiles;
import qg.qgent.skill.service.ProjectSkillLock;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkSession;

/** 从 CodingTools 公共入口验证进程内文件查找与文本检索。 */
class CodingToolsSearchTest {
    private static final long ACTOR_ID = 99L;
    private static final long PROJECT_ID = 7L;
    private static final long WORKSPACE_ID = 11L;

    @TempDir Path root;
    private Path workspace;
    private CodingTools tools;
    private SandboxFiles files;

    @BeforeEach
    void setUp() {
        var directories = new ProjectDirectoryService(root.toString(), root.toString());
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        RepositoryFileResolver resolver = new RepositoryFileResolver();
        WorkspaceMapper mapper = mock(WorkspaceMapper.class);
        WorkspaceEntity entity = new WorkspaceEntity();
        entity.setId(WORKSPACE_ID);
        entity.setProjectId(PROJECT_ID);
        when(mapper.selectById(WORKSPACE_ID)).thenReturn(entity);
        files =
            new SandboxFiles(
                paths,
                mapper,
                new FileReadTool(resolver),
                new FileWriteTool(resolver),
                new FileEditTool(resolver),
                new FileSearchTool(resolver),
                directories,
                new ProjectSkillLock(),
                mock(ProjectAccessService.class));
        workspace = paths.resolveLocal(PROJECT_ID + "/workspaces/" + WORKSPACE_ID);
        WorkSession session = mock(WorkSession.class);
        when(session.workspaceId()).thenReturn(WORKSPACE_ID);
        when(session.readableWorkspaceId()).thenReturn(WORKSPACE_ID);
        when(session.ensureLease()).thenReturn(WORKSPACE_ID);
        tools = new CodingTools(ACTOR_ID, PROJECT_ID, session, files);
    }

    @Test
    void findsAndGrepsSkillsWithReusablePathsEvenWithoutAWorkspace() throws Exception {
        Path skill = Files.createDirectories(root.resolve("7/skills/review/references"));
        Files.writeString(skill.resolve("checklist.md"), "needle\n");
        var withoutWorkspace = new CodingTools(ACTOR_ID, PROJECT_ID, mock(WorkSession.class), files);

        assertThat(withoutWorkspace.findFiles("**/*.md", "/qgents/skills", null).text())
            .isEqualTo("/qgents/skills/review/references/checklist.md");
        assertThat(withoutWorkspace.grepSearch("needle", true, "/qgents/skills/review", "*.md", false,
            null, null, List.of("/qgents/skills/review/references/checklist.md")).text())
            .isEqualTo("/qgents/skills/review/references/checklist.md:1:needle");

        write("README.md", "needle\n");
        assertThat(tools.grepSearch("needle", true, "/qgents/skills", null, false, "files",
            null, List.of("README.md")).text()).isEqualTo("/qgents/skills/review/references/checklist.md\nREADME.md");
    }

    @Test
    void findFilesReturnsSortedRelativePathsAndSkipsCommonIgnoredDirectories() throws Exception {
        write("src/z.java", "class Z {}\n");
        write("src/a.java", "class A {}\n");
        write("src/nested/Main.java", "class Main {}\n");
        write("README.md", "readme\n");
        for (String ignored :
                List.of(
                    ".git",
                    "node_modules/pkg",
                    "target",
                    "build",
                    "dist",
                    ".gradle",
                    ".qgents-output")) {
            write(ignored + "/Ignored.java", "class Ignored {}\n");
        }

        assertThat(tools.findFiles("**/*.java", null, null).text())
            .isEqualTo("src/a.java\nsrc/nested/Main.java\nsrc/z.java");
        assertThat(tools.findFiles("**/*.java", "src", null).text())
            .isEqualTo("src/a.java\nsrc/nested/Main.java\nsrc/z.java");
        assertThat(tools.findFiles("*.java", "src", null).text())
            .isEqualTo("src/a.java\nsrc/z.java");
        assertThat(tools.findFiles("*.java", null, null).text())
            .isEqualTo("No files found.");
        assertThat(tools.findFiles("**/*.java", null, 1).text())
            .isEqualTo(
                "src/a.java\n\n[Results truncated at 1 file. Narrow path or glob to see more.]");
    }

    @Test
    void findAndGrepKeepTheirDistinctGlobScopesAndDoNotCreateMissingDirectories() throws Exception {
        write("src/nested/Main.java", "needle\n");
        assertThat(tools.findFiles("*.java", "src", null).text()).isEqualTo("No files found.");
        assertThat(tools.grepSearch("needle", true, "src", "*.java", false, "files", null, null).text())
            .isEqualTo("src/nested/Main.java");
        assertThat(tools.findFiles("*.java", "src/nested/Main.java", null).text())
            .isEqualTo("No files found.");
        assertThat(tools.grepSearch("needle", true, "src/nested/Main.java", "*.java", false, "files", null, null).text())
            .isEqualTo("src/nested/Main.java");
        assertThat(tools.grepSearch("needle", true, "src/nested/Main.java", "{,*.txt}", false, "files", null, null).text())
            .isEqualTo("No matches found.");
        assertThat(tools.findFiles("**/*", "missing/nested", null).text()).isEqualTo("No files found.");
        assertThat(tools.grepSearch("needle", true, "missing/nested", null, false, null, null, null).text())
            .isEqualTo("No matches found.");
        assertThat(workspace.resolve("missing")).doesNotExist();
    }

    @Test
    void findFilesDefaultsTo200AndSupportsLimitUpTo1000() throws Exception {
        for (int index = 0; index < 250; index++) {
            write(String.format("many/f%03d.txt", index), "content\n");
        }

        ToolOutput defaults = tools.findFiles("many/*.txt", null, null);
        String notice =
            "\n\n[Results truncated at 200 files. Narrow path or glob to see more.]";
        assertThat(defaults.text()).endsWith(notice);
        List<String> selected =
            defaults.text().substring(0, defaults.text().length() - notice.length()).lines().toList();
        assertThat(selected)
            .hasSize(200)
            .startsWith("many/f000.txt")
            .endsWith("many/f199.txt");

        ToolOutput all = tools.findFiles("many/*.txt", null, 1000);
        assertThat(all.text()).doesNotContain("truncated");
        assertThat(all.text().lines().toList())
            .hasSize(250)
            .startsWith("many/f000.txt")
            .endsWith("many/f249.txt");
    }

    @Test
    void grepSearchSupportsRegexFixedStringsCasePathGlobAndFilesMode() throws Exception {
        write(
            "README.md",
            "alpha.one in docs\n");
        write(
            "src/App.java",
            """
            class App {
              void run() {
                String token = "alpha.one";
                log(token);
              }
            }
            """);
        write("src/Other.java", "// ALPHA.one literal\nclass Other {}\n");
        write("literal.txt", "a+b [x]\naab x\n");

        assertThat(tools.grepSearch("alpha\\.one", null, null, null, null, null, null, null).text())
            .isEqualTo(
                "README.md:1:alpha.one in docs\n"
                    + "src/App.java:3:    String token = \"alpha.one\";");
        assertThat(
                tools.grepSearch("a+b [x]", true, null, null, null, null, null, null).text())
            .isEqualTo("literal.txt:1:a+b [x]");
        assertThat(
                tools.grepSearch("a+b [x]", false, null, null, null, null, null, null).text())
            .isEqualTo("literal.txt:2:aab x");

        assertThat(tools.grepSearch("ALPHA\\.ONE", null, null, null, false, null, null, null).text())
            .isEqualTo("No matches found.");
        assertThat(tools.grepSearch("ALPHA\\.ONE", null, null, null, true, null, null, null).text())
            .isEqualTo(
                "README.md:1:alpha.one in docs\n"
                    + "src/App.java:3:    String token = \"alpha.one\";\n"
                    + "src/Other.java:1:// ALPHA.one literal");
        assertThat(
                tools.grepSearch("alpha\\.one", null, "src", null, true, null, null, null).text())
            .isEqualTo(
                "src/App.java:3:    String token = \"alpha.one\";\n"
                    + "src/Other.java:1:// ALPHA.one literal");
        assertThat(
                tools.grepSearch("alpha\\.one", null, null, "*.java", true, null, null, null).text())
            .isEqualTo(
                "src/App.java:3:    String token = \"alpha.one\";\n"
                    + "src/Other.java:1:// ALPHA.one literal");
        assertThat(
                tools.grepSearch("alpha\\.one", null, null, null, true, "files", null, null).text())
            .isEqualTo("README.md\nsrc/App.java\nsrc/Other.java");
    }

    @Test
    void grepSearchCombinesPathAndPathsAndDeduplicatesOverlappingMatches() throws Exception {
        write("src/nested/App.java", "needle\n");
        write("src/nested/deep/Config.java", "needle\n");
        write("docs/notes.md", "needle\n");
        write("excluded.txt", "needle\n");
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        var grep = registry.callbacks().stream()
            .filter(callback -> callback.name().equals("grep_search"))
            .findFirst().orElseThrow();

        String input = """
            {"pattern":"needle","path":"src","paths":["missing","src/./nested","docs/notes.md",
            "src/nested/App.java"],"glob":"{nested/*.java,deep/*.java,*.md}"}
            """;
        assertThat(grep.execute(input).text())
            .isEqualTo("docs/notes.md:1:needle\nsrc/nested/App.java:1:needle\nsrc/nested/deep/Config.java:1:needle");
        assertThat(grep.execute("""
            {"pattern":"needle","paths":["missing","also-missing"]}
            """).text()).isEqualTo("No matches found.");
        assertThatThrownBy(() -> grep.execute("""
            {"pattern":"needle","paths":["src","../outside"]}
            """)).hasMessageContaining("must stay inside workspace");
    }

    @Test
    void grepSearchIncludesContextLinesWithoutDuplicatingOverlaps() throws Exception {
        write(
            "src/App.java",
            """
            class App {
              void run() {
                String token = "alpha.one";
                log(token);
              }
            }
            """);

        assertThat(
                tools.grepSearch(
                    "alpha\\.one", null, "src/App.java", null, null, null, 1, null).text())
            .isEqualTo(
                "src/App.java-2-  void run() {\n"
                    + "src/App.java:3:    String token = \"alpha.one\";\n"
                    + "src/App.java-4-    log(token);");
        assertThat(
                tools.grepSearch("class|log", null, "src/App.java", null, null, null, 1, null).text())
            .isEqualTo(
                "src/App.java:1:class App {\n"
                    + "src/App.java-2-  void run() {\n"
                    + "src/App.java-3-    String token = \"alpha.one\";\n"
                    + "src/App.java:4:    log(token);\n"
                    + "src/App.java-5-  }");
        assertThat(
                tools.grepSearch("class App", null, "src/App.java", null, null, null, 5, null).text())
            .isEqualTo(
                "src/App.java:1:class App {\n"
                    + "src/App.java-2-  void run() {\n"
                    + "src/App.java-3-    String token = \"alpha.one\";\n"
                    + "src/App.java-4-    log(token);\n"
                    + "src/App.java-5-  }\n"
                    + "src/App.java-6-}");
    }

    @Test
    void grepSearchSkipsIgnoredDirectoriesAndBinaryFiles() throws Exception {
        write("src/app.txt", "needle\n");
        for (String ignored :
                List.of(".git", "node_modules", "target", "build", "dist", ".gradle")) {
            write(ignored + "/ignored.txt", "needle\n");
        }
        Files.write(
            workspace.resolve("binary.bin"),
            new byte[] {'n', 'e', 'e', 'd', 'l', 'e', 0, 'n', 'e', 'e', 'd', 'l', 'e'});
        Files.write(
            workspace.resolve("binary.dat"),
            new byte[] {(byte) 0xff, (byte) 0xfe, 'n', 'e', 'e', 'd', 'l', 'e'});

        assertThat(tools.grepSearch("needle", null, null, null, null, null, null, null).text())
            .isEqualTo("src/app.txt:1:needle");
        assertThat(tools.grepSearch("needle", null, null, null, null, "files", null, null).text())
            .isEqualTo("src/app.txt");
    }

    @Test
    void invalidSearchInputsAndPathTraversalAreRejected() throws Exception {
        write("src/app.txt", "needle\n");

        assertThatThrownBy(() -> tools.findFiles("**/*", "../outside", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.findFiles("**/*", "/absolute", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                () -> tools.grepSearch("needle", null, "../outside", null, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class);

        ToolOutput badRegex =
            tools.grepSearch("[unclosed", null, null, null, null, null, null, null);
        assertThat(badRegex.isFailed()).isTrue();
        assertThat(badRegex.errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        assertThat(badRegex.text()).doesNotContainPattern("[\\u4e00-\\u9fff]");

        ToolOutput badGlob = tools.findFiles("[unclosed", null, null);
        assertThat(badGlob.isFailed()).isTrue();
        assertThat(badGlob.errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        assertThat(badGlob.text()).doesNotContainPattern("[\\u4e00-\\u9fff]");

        assertThat(tools.findFiles("**/*", "missing", null).text())
            .isEqualTo("No files found.");
        assertThat(tools.grepSearch("needle", null, "missing", null, null, null, null, null).text())
            .isEqualTo("No matches found.");
    }

    @Test
    void searchSkipsAndRejectsSymbolicLinkEscapesWhenSupported() throws Exception {
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "top-secret\n");
        write("visible.txt", "safe\n");
        try {
            Files.createSymbolicLink(workspace.resolve("escape"), outside);
            Files.createSymbolicLink(workspace.resolve("secret-link.txt"), outside.resolve("secret.txt"));
        } catch (UnsupportedOperationException | IOException | SecurityException exception) {
            return;
        }

        assertThat(tools.readFile("secret-link.txt", null, null, null).errorCode())
            .isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.findFiles("**/*", "escape", null).errorCode())
            .isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.grepSearch("top-secret", null, "escape", null, null, null, null, null).errorCode())
            .isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.findFiles("**/*", null, null).text()).isEqualTo("visible.txt");
        assertThat(tools.grepSearch("top-secret", null, null, null, null, null, null, null).text())
            .isEqualTo("No matches found.");
    }

    @Test
    void grepSearchTruncatesAt200MatchesOr50KiBBeforeReturningAll() throws Exception {
        StringBuilder many = new StringBuilder();
        for (int index = 1; index <= 250; index++) {
            many.append("match-").append(index).append('\n');
        }
        write("many/matches.txt", many.toString());

        String matchNotice =
            "\n\n[Results truncated at 200 matches. Narrow pattern, path, or glob to see more.]";
        ToolOutput matches =
            tools.grepSearch("match-", null, null, null, null, null, null, null);
        assertThat(matches.text()).endsWith(matchNotice).doesNotContain("match-201");
        List<String> matchLines =
            matches.text()
                .substring(0, matches.text().length() - matchNotice.length())
                .lines()
                .toList();
        assertThat(matchLines)
            .hasSize(200)
            .startsWith("many/matches.txt:1:match-1")
            .endsWith("many/matches.txt:200:match-200");

        StringBuilder large = new StringBuilder();
        for (int index = 1; index <= 250; index++) {
            large.append("needle ").append("x".repeat(1500)).append('\n');
        }
        write("large.txt", large.toString());
        ToolOutput bytes = tools.grepSearch("needle", null, null, null, null, null, null, null);
        String byteNotice =
            "\n\n[Output truncated at 50 KiB. Narrow pattern, path, or glob to see more.]";
        assertThat(bytes.text()).endsWith(byteNotice).doesNotContain("200 matches");
        String byteBody =
            bytes.text().substring(0, bytes.text().length() - byteNotice.length());
        assertThat(byteBody.getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(FileSearchTool.MAX_OUTPUT_BYTES);
        assertThat(byteBody.lines().count()).isLessThan(200);

        for (int index = 0; index < 201; index++) {
            write(String.format("files/f%03d.txt", index), "hit\n");
        }
        ToolOutput files = tools.grepSearch("hit", null, null, null, null, "files", null, null);
        String fileNotice =
            "\n\n[Results truncated at 200 files. Narrow path or glob to see more.]";
        assertThat(files.text()).endsWith(fileNotice);
        assertThat(files.text().substring(0, files.text().length() - fileNotice.length()).lines())
            .hasSize(200);
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = workspace.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
