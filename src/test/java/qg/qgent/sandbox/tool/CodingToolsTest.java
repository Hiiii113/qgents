package qg.qgent.sandbox.tool;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import qg.qgent.common.web.ApiException;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.execution.handler.*;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.service.*;
import qg.qgent.skill.service.ProjectSkillLock;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkSession;

/** 从文件工具公共入口验证真实文件读写，不依赖沙箱进程。 */
class CodingToolsTest {
    private static final Pattern CONTINUE_PATTERN =
        Pattern.compile("Continue with startLine=(\\d+)(?:, byteOffset=(\\d+))?\\.");
    private static final long ACTOR_ID = 99L;
    private static final long PROJECT_ID = 7L;

    @TempDir Path root;
    private final ObjectMapper json = new ObjectMapper();
    private final WorkspaceMapper workspaces = mock(WorkspaceMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private WorkSession session;
    private SandboxFiles files;
    private WorkspacePathResolver paths;
    private Path workspace;

    @BeforeEach
    void setUp() {
        var directories = new ProjectDirectoryService(root.toString(), root.toString());
        paths = new WorkspacePathResolver(directories);
        var resolver = new RepositoryFileResolver();
        files =
            new SandboxFiles(
                paths,
                workspaces,
                new FileReadTool(resolver),
                new FileWriteTool(resolver),
                new FileEditTool(resolver),
                new FileSearchTool(resolver),
                directories,
                new ProjectSkillLock(),
                access);
        workspace = workspace(1L);
        session = session(1L);
    }

    private Path workspace(Long id) {
        registerWorkspace(id);
        return paths.resolveLocal(PROJECT_ID + "/workspaces/" + id);
    }

    private WorkspaceEntity registerWorkspace(Long id) {
        WorkspaceEntity entity = new WorkspaceEntity();
        entity.setId(id);
        entity.setProjectId(PROJECT_ID);
        when(workspaces.selectById(id)).thenReturn(entity);
        return entity;
    }

    private WorkSession session(Long id) {
        var workSession = mock(WorkSession.class);
        when(workSession.workspaceId()).thenReturn(id);
        when(workSession.readableWorkspaceId()).thenReturn(id);
        when(workSession.ensureLease()).thenReturn(id);
        return workSession;
    }

    private CodingTools tools() {
        return new CodingTools(ACTOR_ID, PROJECT_ID, session, files);
    }

    @Test
    void skillFilesCanBeWrittenReadAndEditedWithoutAWorkspace() throws Exception {
        long skillProject = PROJECT_ID + 1;
        CodingTools tools = new CodingTools(ACTOR_ID, skillProject, mock(WorkSession.class), files);
        String path = "/qgents/skills/review/references/checklist.md";

        assertThat(tools.writeFile(path, "Review the draft\n").isOk()).isTrue();
        assertThat(tools.readFile(path, null, null, null).text()).isEqualTo("Review the draft\n");
        assertThat(tools.editFile(path, List.of(new CodingTools.EditSpec("draft", "patch"))).isOk()).isTrue();
        assertThat(root.resolve(skillProject + "/skills/review/references/checklist.md"))
            .hasContent("Review the patch\n");
        assertThat(root.resolve(skillProject + "/workspaces")).doesNotExist();
    }

    @Test
    void missingSkillsDirectoryIsNotCreatedByReadsEditsOrSearches() {
        long emptyProject = PROJECT_ID + 2;
        var tools = new CodingTools(ACTOR_ID, emptyProject, mock(WorkSession.class), files);

        assertThat(tools.readFile("/qgents/skills/missing/SKILL.md", null, null, null).errorCode())
            .isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.editFile("/qgents/skills/missing/SKILL.md",
            List.of(new CodingTools.EditSpec("a", "b"))).errorCode()).isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.findFiles("**/*.md", "/qgents/skills", null).text()).isEqualTo("No files found.");
        assertThat(tools.grepSearch("needle", true, "/qgents/skills", null, false, null, null, null).text())
            .isEqualTo("No matches found.");
        assertThat(root.resolve(emptyProject + "/skills")).doesNotExist();
    }

    @Test
    void skillFileOperationsEnforceProjectMembership() {
        long deniedProject = PROJECT_ID + 3;
        when(access.requireProjectMember(deniedProject, ACTOR_ID))
            .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或无权访问"));
        var tools = new CodingTools(ACTOR_ID, deniedProject, mock(WorkSession.class), files);
        String path = "/qgents/skills/review/SKILL.md";

        for (ToolOutput output : List.of(
            tools.readFile(path, null, null, null),
            tools.writeFile(path, "blocked"),
            tools.editFile(path, List.of(new CodingTools.EditSpec("a", "b"))),
            tools.findFiles("**/*.md", "/qgents/skills", null),
            tools.grepSearch("needle", true, "/qgents/skills", null, false, null, null, null))) {
            assertThat(output.isFailed()).isTrue();
            assertThat(output.errorCode()).isEqualTo("PROJECT_NOT_FOUND");
            assertThat(output.text()).contains("Project does not exist").doesNotContain("项目不存在");
        }
        assertThat(root.resolve(deniedProject + "/skills")).doesNotExist();
    }

    @Test
    void skillFilePathsRejectTraversalAndLookalikePrefixes() {
        CodingTools tools = new CodingTools(ACTOR_ID, PROJECT_ID, mock(WorkSession.class), files);

        assertThatThrownBy(() -> tools.writeFile("/qgents/skills/../outside.md", "no"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.writeFile("/qgents/skills-old/outside.md", "no"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThat(root.resolve(PROJECT_ID + "/outside.md")).doesNotExist();
    }

    @Test
    void skillFileToolsRejectLinksOutsideTheProjectSkillsRoot() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path document = Files.writeString(outside.resolve("secret.md"), "private");
        Path skills = Files.createDirectories(root.resolve(PROJECT_ID + "/skills"));
        try {
            Files.createSymbolicLink(skills.resolve("linked"), outside);
        } catch (UnsupportedOperationException | IOException | SecurityException unavailable) {
            assumeTrue(false, "Symbolic links are unavailable");
        }
        var tools = new CodingTools(ACTOR_ID, PROJECT_ID, mock(WorkSession.class), files);
        String path = "/qgents/skills/linked/secret.md";

        assertThat(tools.readFile(path, null, null, null).errorCode()).isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.writeFile(path, "changed").errorCode()).isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.editFile(path, List.of(new CodingTools.EditSpec("private", "changed"))).errorCode())
            .isEqualTo("TOOL_PATH_INVALID");
        assertThat(document).hasContent("private");
    }

    private ToolCallback callback(CodingTools tools, String name) {
        var registry = new ToolRegistry(json);
        registry.register(tools);
        return registry.callbacks().stream()
            .filter(c -> c.name().equals(name))
            .findFirst()
            .orElseThrow();
    }

    @Test
    void exposesStructuredEnglishReadWriteEditWithBatchEditSchemaAndNoVersionOrReplaceAllArguments()
        throws Exception {
        var registry = new ToolRegistry(json);
        registry.register(tools());
        assertThat(registry.callbacks())
            .extracting(ToolCallback::name)
            .containsExactlyInAnyOrder(
                "read_file", "find_files", "grep_search", "write_file", "edit_file");
        var parallelTools = java.util.Set.of("read_file", "find_files", "grep_search");
        assertThat(registry.callbacks()).allSatisfy(callback -> {
            assertThat(callback.description()).doesNotContainPattern("[\\u4e00-\\u9fff]");
            assertThat(callback.inputSchema().toString())
                .doesNotContain("expectedHash", "sha256", "replaceAll")
                .doesNotContainPattern("[\\u4e00-\\u9fff]");
            assertThat(callback.parallel("{}")).isEqualTo(parallelTools.contains(callback.name()));
        });
        assertThat(
            registry.callbacks().stream()
                .filter(c -> c.name().equals("read_file"))
                .findFirst()
                .orElseThrow()
                .inputSchema().toString())
            .contains("startLine", "lineCount", "byteOffset");

        JsonNode editSchema =
            registry.callbacks().stream()
                    .filter(c -> c.name().equals("edit_file"))
                    .findFirst()
                    .orElseThrow()
                    .inputSchema();
        assertThat(editSchema.get("additionalProperties").asBoolean()).isFalse();
        assertThat(editSchema.get("required"))
            .extracting(JsonNode::asText)
            .containsExactlyInAnyOrder("path", "edits");
        JsonNode props = editSchema.get("properties");
        assertThat(props.has("path")).isTrue();
        assertThat(props.has("edits")).isTrue();
        assertThat(props.has("oldText")).isFalse();
        assertThat(props.has("newText")).isFalse();
        assertThat(props.has("replaceAll")).isFalse();
        JsonNode itemSchema = props.get("edits").get("items");
        assertThat(props.get("edits").get("type").asText()).isEqualTo("array");
        assertThat(itemSchema.get("type").asText()).isEqualTo("object");
        assertThat(itemSchema.get("additionalProperties").asBoolean()).isFalse();
        assertThat(itemSchema.get("required"))
            .extracting(JsonNode::asText)
            .containsExactlyInAnyOrder("oldText", "newText");
        assertThat(itemSchema.get("properties").has("oldText")).isTrue();
        assertThat(itemSchema.get("properties").has("newText")).isTrue();
        assertThat(itemSchema.get("properties").has("replaceAll")).isFalse();

        JsonNode findSchema =
            registry.callbacks().stream()
                    .filter(c -> c.name().equals("find_files"))
                    .findFirst()
                    .orElseThrow()
                    .inputSchema();
        assertThat(findSchema.get("required"))
            .extracting(JsonNode::asText)
            .containsExactly("glob");
        assertThat(findSchema.get("properties").has("path")).isTrue();
        assertThat(findSchema.get("properties").has("limit")).isTrue();

        JsonNode grepSchema =
            registry.callbacks().stream()
                    .filter(c -> c.name().equals("grep_search"))
                    .findFirst()
                    .orElseThrow()
                    .inputSchema();
        assertThat(grepSchema.get("required"))
            .extracting(JsonNode::asText)
            .containsExactly("pattern");
        for (String parameter :
            List.of("fixedStrings", "path", "glob", "ignoreCase", "mode", "contextLines")) {
            assertThat(grepSchema.get("properties").has(parameter)).isTrue();
        }
    }

    @Test
    void readReturnsRawFileTextWithoutLineNumbersOrJsonEnvelopeForLfCrlfAndEmptyFiles() throws Exception {
        Files.writeString(workspace.resolve("lf.txt"), "alpha\nbeta\n", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("crlf.txt"), "one\r\ntwo\r\n", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("noeol.txt"), "first\nlast", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("empty.txt"), "", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("newline.txt"), "\n", StandardCharsets.UTF_8);

        var tools = tools();
        ToolOutput lf = tools.readFile("lf.txt", null, null, null);
        assertThat(lf.isOk()).isTrue();
        assertThat(lf.text()).isEqualTo("alpha\nbeta\n").doesNotContain("\"ok\"", "\"lines\"", "\"sha256\"");

        assertThat(tools.readFile("crlf.txt", null, null, null).text()).isEqualTo("one\r\ntwo\r\n");
        assertThat(tools.readFile("noeol.txt", null, null, null).text()).isEqualTo("first\nlast");
        assertThat(tools.readFile("empty.txt", null, null, null).text()).isEmpty();
        assertThat(tools.readFile("newline.txt", null, null, null).text()).isEqualTo("\n");
    }

    @Test
    void readSupportsExplicitLineRangesAndReportsEofBeyondLastLine() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            sb.append("line-").append(i).append("\r\n");
        }
        Files.writeString(workspace.resolve("ranged.txt"), sb.toString(), StandardCharsets.UTF_8);

        var tools = tools();
        ToolOutput slice = tools.readFile("ranged.txt", 4, 3, null);
        assertThat(slice.isOk()).isTrue();
        assertThat(slice.text())
            .startsWith("line-4\r\nline-5\r\nline-6\r\n")
            .contains("Continue with startLine=7.");

        ToolOutput tail = tools.readFile("ranged.txt", 9, 5, null);
        assertThat(tail.isOk()).isTrue();
        assertThat(tail.text()).isEqualTo("line-9\r\nline-10\r\n");

        ToolOutput pastEof = tools.readFile("ranged.txt", 11, null, null);
        assertThat(pastEof.isOk()).isTrue();
        assertThat(pastEof.text()).contains("End of file", "10 lines");
    }

    @Test
    void readTruncatesAt2000LinesOr50KiBWhicheverHitsFirstAndContinuesLosslessly() throws Exception {
        // 1) 2005 short lines -> hits 2000-line limit before 50 KiB
        StringBuilder manyLines = new StringBuilder();
        for (int i = 1; i <= 2005; i++) {
            manyLines.append("L").append(i).append('\n');
        }
        Files.writeString(workspace.resolve("many-lines.txt"), manyLines.toString(), StandardCharsets.UTF_8);

        var tools = tools();
        ToolOutput firstLines = tools.readFile("many-lines.txt", null, null, null);
        assertThat(firstLines.isOk()).isTrue();
        assertThat(firstLines.text()).contains("2000-line limit", "Continue with startLine=2001.");
        assertThat(readAllViaContinuation(tools, "many-lines.txt")).isEqualTo(manyLines.toString());

        // 2) 1000 lines x 100 bytes -> hits 50 KiB (51,200 bytes) before 2000 lines
        StringBuilder largeBytes = new StringBuilder();
        for (int i = 1; i <= 1000; i++) {
            largeBytes.append(String.format("%04d:", i)).append("a".repeat(94)).append('\n');
        }
        Files.writeString(workspace.resolve("large-bytes.txt"), largeBytes.toString(), StandardCharsets.UTF_8);

        ToolOutput firstChunk = tools.readFile("large-bytes.txt", null, null, null);
        assertThat(firstChunk.isOk()).isTrue();
        assertThat(firstChunk.text()).contains("50 KiB limit", "Continue with startLine=513.");
        assertThat(stripNotice(firstChunk.text()).getBytes(StandardCharsets.UTF_8).length)
            .isLessThanOrEqualTo(FileReadTool.MAX_BYTES);
        assertThat(readAllViaContinuation(tools, "large-bytes.txt")).isEqualTo(largeBytes.toString());
    }

    @Test
    void readHandlesMultiByteUtf8SurrogatesAndUltraLongLinesWithAdvancingContinuation() throws Exception {
        // 3-byte CJK ultra-long single line (120,000 bytes > 50 KiB)
        String cjk = "汉".repeat(40_000);
        Files.writeString(workspace.resolve("cjk-long.txt"), cjk, StandardCharsets.UTF_8);

        // 4-byte emoji surrogate-pair ultra-long single line (80,000 bytes > 50 KiB)
        String emojis = "😀".repeat(20_000);
        Files.writeString(workspace.resolve("emoji-long.txt"), emojis, StandardCharsets.UTF_8);

        // Short lines followed by ultra-long line followed by trailing line
        String mixed = "head-1\nhead-2\n" + "中".repeat(25_000) + "\ntail-line\n";
        Files.writeString(workspace.resolve("mixed-long.txt"), mixed, StandardCharsets.UTF_8);

        // Exact 50 KiB line followed by CRLF and next line (must not split CRLF)
        String crlfEdge = "b".repeat(FileReadTool.MAX_BYTES - 1) + "\r\nsecond\r\n";
        Files.writeString(workspace.resolve("crlf-edge.txt"), crlfEdge, StandardCharsets.UTF_8);

        var tools = tools();
        ToolOutput cjkFirst = tools.readFile("cjk-long.txt", null, null, null);
        assertThat(cjkFirst.isOk()).isTrue();
        assertThat(cjkFirst.text()).contains("Continue with startLine=1, byteOffset=51198.");
        assertThat(stripNotice(cjkFirst.text()).getBytes(StandardCharsets.UTF_8).length).isEqualTo(51_198);

        assertThat(readAllViaContinuation(tools, "cjk-long.txt")).isEqualTo(cjk);
        assertThat(readAllViaContinuation(tools, "emoji-long.txt")).isEqualTo(emojis);
        assertThat(readAllViaContinuation(tools, "mixed-long.txt")).isEqualTo(mixed);
        assertThat(readAllViaContinuation(tools, "crlf-edge.txt")).isEqualTo(crlfEdge);

        // Misaligned byteOffset inside a multi-byte character aligns cleanly to the next codepoint,
        // and byteOffset past end of line guides continuation to startLine+1.
        Files.writeString(workspace.resolve("mb.txt"), "中文\nnext\n", StandardCharsets.UTF_8);
        assertThat(tools.readFile("mb.txt", 1, null, 1).text()).isEqualTo("文\nnext\n");
        assertThat(tools.readFile("mb.txt", 1, null, 100).text()).contains("Continue with startLine=2.");
    }

    @Test
    void writeCreatesAndOverwritesDirectlyWithoutPriorRead() throws Exception {
        Files.writeString(workspace.resolve("existing.txt"), "old content", StandardCharsets.UTF_8);
        var tools = tools();

        ToolOutput created = tools.writeFile("src/notes.txt", "one\ntwo\n");
        assertThat(created.isOk()).isTrue();
        assertThat(created.text()).contains("Created src/notes.txt").doesNotContain("\"ok\"", "one\ntwo");
        assertThat(workspace.resolve("src/notes.txt")).hasContent("one\ntwo\n");

        ToolOutput overwritten = tools.writeFile("existing.txt", "brand new");
        assertThat(overwritten.isOk()).isTrue();
        assertThat(overwritten.text()).contains("Wrote existing.txt").doesNotContain("brand new");
        assertThat(workspace.resolve("existing.txt")).hasContent("brand new");

        ToolOutput unchanged = tools.writeFile("existing.txt", "brand new");
        assertThat(unchanged.isOk()).isTrue();
        assertThat(unchanged.text()).contains("No changes to existing.txt");

        ToolOutput hidden = tools.writeFile("./.gitignore", "build\n");
        assertThat(hidden.isOk()).isTrue();
        assertThat(workspace.resolve(".gitignore")).hasContent("build\n");
        assertThat(tools().writeFile(".gitignore", "target\n").isOk()).isTrue();
        assertThat(workspace.resolve(".gitignore")).hasContent("target\n");
    }

    @Test
    void editWorksWithoutPriorReadAndSucceedsAfterExternalChangesElsewhere() throws Exception {
        Files.writeString(workspace.resolve("app.txt"), "header\nkeep-me\ntarget-line\nfooter\n");
        var tools = tools();

        // No prior read_file required
        ToolOutput firstEdit =
            tools.editFile("app.txt", List.of(new CodingTools.EditSpec("target-line", "updated-line")));
        assertThat(firstEdit.isOk()).isTrue();
        assertThat(firstEdit.text()).contains("app.txt", "1 edit");
        assertThat(workspace.resolve("app.txt")).hasContent("header\nkeep-me\nupdated-line\nfooter\n");

        // External process modifies another part of the file; editing our untouched section still succeeds
        Files.writeString(workspace.resolve("app.txt"), "EXTERNAL-HEADER\nkeep-me\nupdated-line\nfooter\n");
        ToolOutput secondEdit =
            tools.editFile("app.txt", List.of(new CodingTools.EditSpec("footer", "new-footer")));
        assertThat(secondEdit.isOk()).isTrue();
        assertThat(workspace.resolve("app.txt"))
            .hasContent("EXTERNAL-HEADER\nkeep-me\nupdated-line\nnew-footer\n");

        // Does not echo replacement text
        String replacement = "- 新行\n".repeat(500);
        ToolOutput largeEdit =
            tools.editFile("app.txt", List.of(new CodingTools.EditSpec("keep-me", replacement)));
        assertThat(largeEdit.isOk()).isTrue();
        assertThat(largeEdit.text()).contains("app.txt", "1 edit").doesNotContain("新行", "\"ok\"");
    }

    @Test
    void batchEditAppliesMultipleIndependentChangesAndDeletionsAtomically() throws Exception {
        Files.writeString(
            workspace.resolve("multi.txt"),
            "alpha = 1\nbeta = 2\nremove-me\ngamma = 3\nfoobar\n");
        ToolCallback edit = callback(tools(), "edit_file");

        // Out-of-order + deletion + adjacent non-overlapping ranges ("foo" + "bar")
        ToolOutput result =
            edit.execute(
                """
                {
                  "path": "multi.txt",
                  "edits": [
                    {"oldText": "gamma = 3", "newText": "gamma = 30"},
                    {"oldText": "remove-me\\n", "newText": ""},
                    {"oldText": "alpha = 1", "newText": "alpha = 10"},
                    {"oldText": "bar", "newText": "BAR"},
                    {"oldText": "foo", "newText": "FOO"}
                  ]
                }
                """);
        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
            .contains("multi.txt", "5 edits")
            .doesNotContain("gamma = 30", "\"ok\"");
        assertThat(Files.readString(workspace.resolve("multi.txt")))
            .isEqualTo("alpha = 10\nbeta = 2\ngamma = 30\nFOOBAR\n");

        // No-op batch reports no changes
        ToolOutput noop =
            edit.execute(
                """
                {
                  "path": "multi.txt",
                  "edits": [{"oldText": "beta = 2", "newText": "beta = 2"}]
                }
                """);
        assertThat(noop.isOk()).isTrue();
        assertThat(noop.text()).contains("No changes", "multi.txt");
    }

    @Test
    void batchEditMatchesEveryItemAgainstOriginalTextWithoutChaining() throws Exception {
        Files.writeString(workspace.resolve("chain.txt"), "start\nmiddle\nend\n");
        ToolCallback edit = callback(tools(), "edit_file");

        // Edit #1 produces "brand-new", edit #2 tries to match "brand-new" -> MUST fail and leave file untouched
        ToolOutput chained =
            edit.execute(
                """
                {
                  "path": "chain.txt",
                  "edits": [
                    {"oldText": "start", "newText": "brand-new"},
                    {"oldText": "brand-new", "newText": "final"}
                  ]
                }
                """);
        assertThat(chained.isFailed()).isTrue();
        assertThat(chained.errorCode()).isEqualTo("EDIT_TEXT_NOT_FOUND");
        assertThat(chained.text()).contains("edits[1]").doesNotContainPattern("[\\u4e00-\\u9fff]");
        assertThat(Files.readString(workspace.resolve("chain.txt"))).isEqualTo("start\nmiddle\nend\n");

        // Swapping two values in one batch works because both match the original text
        ToolOutput swap =
            edit.execute(
                """
                {
                  "path": "chain.txt",
                  "edits": [
                    {"oldText": "start", "newText": "end"},
                    {"oldText": "end", "newText": "start"}
                  ]
                }
                """);
        assertThat(swap.isOk()).isTrue();
        assertThat(swap.text()).contains("chain.txt", "2 edits");
        assertThat(Files.readString(workspace.resolve("chain.txt"))).isEqualTo("end\nmiddle\nstart\n");
    }

    @Test
    void batchEditRejectsMissingAmbiguousAndOverlappingRangesWithoutPartialWrites() throws Exception {
        String original = "alpha beta gamma\nrepeat repeat\naaa\n";
        Path file = workspace.resolve("atomic.txt");
        Files.writeString(file, original);
        ToolCallback edit = callback(tools(), "edit_file");

        // 1) Later item not found -> earlier valid item must NOT be written
        ToolOutput laterMissing =
            edit.execute(
                """
                {
                  "path": "atomic.txt",
                  "edits": [
                    {"oldText": "alpha", "newText": "ALPHA"},
                    {"oldText": "does-not-exist", "newText": "X"}
                  ]
                }
                """);
        assertThat(laterMissing.isFailed()).isTrue();
        assertThat(laterMissing.errorCode()).isEqualTo("EDIT_TEXT_NOT_FOUND");
        assertThat(laterMissing.text()).contains("edits[1]").doesNotContainPattern("[\\u4e00-\\u9fff]");
        assertThat(Files.readString(file)).isEqualTo(original);

        // 2) Ambiguous multiple matches
        ToolOutput ambiguous =
            edit.execute(
                """
                {
                  "path": "atomic.txt",
                  "edits": [
                    {"oldText": "alpha", "newText": "ALPHA"},
                    {"oldText": "repeat", "newText": "ONCE"}
                  ]
                }
                """);
        assertThat(ambiguous.isFailed()).isTrue();
        assertThat(ambiguous.errorCode()).isEqualTo("EDIT_TEXT_AMBIGUOUS");
        assertThat(ambiguous.text())
            .contains("edits[1]")
            .doesNotContain("replaceAll")
            .doesNotContainPattern("[\\u4e00-\\u9fff]");
        assertThat(Files.readString(file)).isEqualTo(original);

        // 3) Self-overlapping ambiguous match ("aa" in "aaa")
        ToolOutput selfOverlap =
            edit.execute(
                """
                {
                  "path": "atomic.txt",
                  "edits": [{"oldText": "aa", "newText": "bb"}]
                }
                """);
        assertThat(selfOverlap.isFailed()).isTrue();
        assertThat(selfOverlap.errorCode()).isEqualTo("EDIT_TEXT_AMBIGUOUS");
        assertThat(selfOverlap.text()).contains("edits[0]");
        assertThat(Files.readString(file)).isEqualTo(original);

        // 4) Identical range across two edits
        ToolOutput identical =
            edit.execute(
                """
                {
                  "path": "atomic.txt",
                  "edits": [
                    {"oldText": "beta", "newText": "B1"},
                    {"oldText": "beta", "newText": "B2"}
                  ]
                }
                """);
        assertThat(identical.isFailed()).isTrue();
        assertThat(identical.errorCode()).isEqualTo("EDIT_RANGE_OVERLAP");
        assertThat(identical.text()).contains("edits[0]", "edits[1]");
        assertThat(Files.readString(file)).isEqualTo(original);

        // 5) Partial overlap ("alpha beta" and "beta gamma")
        ToolOutput partialOverlap =
            edit.execute(
                """
                {
                  "path": "atomic.txt",
                  "edits": [
                    {"oldText": "alpha beta", "newText": "X"},
                    {"oldText": "beta gamma", "newText": "Y"}
                  ]
                }
                """);
        assertThat(partialOverlap.isFailed()).isTrue();
        assertThat(partialOverlap.errorCode()).isEqualTo("EDIT_RANGE_OVERLAP");
        assertThat(partialOverlap.text()).contains("edits[0]", "edits[1]");
        assertThat(Files.readString(file)).isEqualTo(original);

        // 6) Nested overlap ("alpha beta gamma" contains "beta")
        ToolOutput nestedOverlap =
            edit.execute(
                """
                {
                  "path": "atomic.txt",
                  "edits": [
                    {"oldText": "aaa", "newText": "AAA"},
                    {"oldText": "alpha beta gamma", "newText": "ALL"},
                    {"oldText": "beta", "newText": "INNER"}
                  ]
                }
                """);
        assertThat(nestedOverlap.isFailed()).isTrue();
        assertThat(nestedOverlap.errorCode()).isEqualTo("EDIT_RANGE_OVERLAP");
        assertThat(nestedOverlap.text()).contains("edits[1]", "edits[2]");
        assertThat(Files.readString(file)).isEqualTo(original);
    }

    @Test
    void batchEditPreservesLfAndCrLfLineEndings() throws Exception {
        Path crlfFile = workspace.resolve("crlf.txt");
        Path lfFile = workspace.resolve("lf.txt");
        Files.writeString(crlfFile, "one\r\ntwo\r\nthree\r\nfour\r\n");
        Files.writeString(lfFile, "one\ntwo\nthree\nfour\n");

        ToolCallback edit = callback(tools(), "edit_file");

        // CRLF file edited with LF inputs -> preserves CRLF
        ToolOutput crlfRes =
            edit.execute(
                """
                {
                  "path": "crlf.txt",
                  "edits": [
                    {"oldText": "one\\ntwo", "newText": "ONE\\nTWO"},
                    {"oldText": "four\\n", "newText": ""}
                  ]
                }
                """);
        assertThat(crlfRes.isOk()).isTrue();
        assertThat(Files.readString(crlfFile)).isEqualTo("ONE\r\nTWO\r\nthree\r\n");

        // LF file edited with CRLF inputs -> preserves LF
        ToolOutput lfRes =
            edit.execute(
                """
                {
                  "path": "lf.txt",
                  "edits": [
                    {"oldText": "one\\r\\ntwo", "newText": "ONE\\r\\nTWO"},
                    {"oldText": "four\\r\\n", "newText": ""}
                  ]
                }
                """);
        assertThat(lfRes.isOk()).isTrue();
        assertThat(Files.readString(lfFile)).isEqualTo("ONE\nTWO\nthree\n");
    }

    @Test
    void legacySingleItemEditAndReplaceAllFormatsAreRejectedThroughToolRegistry() throws Exception {
        Path file = workspace.resolve("legacy.txt");
        Files.writeString(file, "old old\n");
        ToolCallback edit = callback(tools(), "edit_file");

        // Legacy single-item payload without edits
        assertThatThrownBy(
                () -> edit.execute("{\"path\":\"legacy.txt\",\"oldText\":\"old\",\"newText\":\"new\"}"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("edits");
        // Legacy single-item payload with replaceAll
        assertThatThrownBy(
                () ->
                    edit.execute(
                        "{\"path\":\"legacy.txt\",\"oldText\":\"old\",\"newText\":\"new\",\"replaceAll\":true}"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("edits");
        // Batch item with legacy replaceAll
        assertThatThrownBy(
                () ->
                    edit.execute(
                        "{\"path\":\"legacy.txt\",\"edits\":[{\"oldText\":\"old old\",\"newText\":\"new\",\"replaceAll\":true}]}"))
            .isInstanceOf(IllegalArgumentException.class);
        // Missing newText in item
        assertThatThrownBy(
                () -> edit.execute("{\"path\":\"legacy.txt\",\"edits\":[{\"oldText\":\"old old\"}]}"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("edits[0]");

        assertThat(Files.readString(file)).isEqualTo("old old\n");
        verify(session, never()).ensureLease();
    }

    @Test
    void switchingWorkspaceOperatesOnSelectedWorkspaceWithoutAffectingPreviousOne() throws Exception {
        Path other = workspace(3L);
        Files.writeString(workspace.resolve("x"), "first");
        Files.writeString(other.resolve("x"), "other");
        var selected = new AtomicReference<>(1L);
        var session = mock(WorkSession.class);
        when(session.workspaceId()).thenAnswer(invocation -> selected.get());
        when(session.readableWorkspaceId()).thenAnswer(invocation -> selected.get());
        when(session.ensureLease()).thenAnswer(invocation -> selected.get());
        var tools = new CodingTools(ACTOR_ID, PROJECT_ID, session, files);

        assertThat(tools.readFile("x", null, null, null).text()).isEqualTo("first");
        selected.set(3L);
        assertThat(tools.readFile("x", null, null, null).text()).isEqualTo("other");
        assertThat(tools.editFile("x", List.of(new CodingTools.EditSpec("other", "edited-other"))).isOk())
            .isTrue();
        assertThat(tools.writeFile("y", "created-in-other").isOk()).isTrue();

        assertThat(other.resolve("x")).hasContent("edited-other");
        assertThat(other.resolve("y")).hasContent("created-in-other");
        assertThat(workspace.resolve("x")).hasContent("first");
        assertThat(workspace.resolve("y")).doesNotExist();
    }

    @Test
    void fileOperationsDoNotDependOnSandboxSession() throws Exception {
        Files.writeString(workspace.resolve("x"), "old");
        when(session.ensure()).thenThrow(new IllegalStateException("Sandbox unavailable"));
        var tools = tools();

        ToolOutput edit = tools.editFile("x", List.of(new CodingTools.EditSpec("old", "new")));
        assertThat(edit.isOk()).isTrue();

        ToolOutput write = tools.writeFile("y", "new");
        assertThat(write.isOk()).isTrue();

        assertThat(tools.readFile("x", null, null, null).text()).isEqualTo("new");
        assertThat(tools.findFiles("*", null, null).text()).contains("x", "y");
        assertThat(tools.grepSearch("new", null, null, null, null, null, null, null).text())
            .contains("x:1:new");
        assertThat(workspace.resolve("x")).hasContent("new");
        assertThat(workspace.resolve("y")).hasContent("new");
        verify(session, times(2)).ensureLease();
        verify(session, never()).ensure();
    }

    @Test
    void missingWorkspaceDirectoryIsNotCreatedByReadsOrSearches() {
        long missingId = 42L;
        registerWorkspace(missingId);
        Path missing = paths.resolveLocalPath(PROJECT_ID + "/workspaces/" + missingId);
        var missingSession = session(missingId);
        var tools = new CodingTools(ACTOR_ID, PROJECT_ID, missingSession, files);

        for (ToolOutput output :
                List.of(
                        tools.readFile("README.md", null, null, null),
                        tools.findFiles("**/*.java", null, null),
                        tools.grepSearch("needle", null, null, null, null, null, null, null))) {
            assertThat(output.isFailed()).isTrue();
            assertThat(output.errorCode()).isEqualTo("WORKSPACE_NOT_READY");
            assertThat(output.text())
                    .contains("No repository has been prepared", "prepare_workspace");
        }

        assertThat(missing).doesNotExist();
        verify(missingSession, never()).ensureLease();
        verify(missingSession, never()).ensure();
    }

    @Test
    void emptyWorkspaceDirectoryAndUncreatedWorkspaceReportWorkspaceNotReady() {
        long emptyId = 44L;
        registerWorkspace(emptyId);
        Path empty = paths.resolveLocal(PROJECT_ID + "/workspaces/" + emptyId);
        var emptyTools = new CodingTools(ACTOR_ID, PROJECT_ID, session(emptyId), files);
        for (ToolOutput output :
                List.of(
                        emptyTools.readFile("README.md", null, null, null),
                        emptyTools.findFiles("**/*.java", null, null),
                        emptyTools.grepSearch("needle", null, null, null, null, null, null, null))) {
            assertThat(output.isFailed()).isTrue();
            assertThat(output.errorCode()).isEqualTo("WORKSPACE_NOT_READY");
            assertThat(output.text())
                    .contains("No repository has been prepared", "prepare_workspace");
        }
        assertThat(empty).exists();

        var noWorkspaceSession = mock(WorkSession.class);
        when(noWorkspaceSession.readableWorkspaceId()).thenReturn(null);
        var noWorkspaceTools = new CodingTools(ACTOR_ID, PROJECT_ID, noWorkspaceSession, files);
        for (ToolOutput output :
                List.of(
                        noWorkspaceTools.readFile("README.md", null, null, null),
                        noWorkspaceTools.findFiles("**/*.java", null, null),
                        noWorkspaceTools.grepSearch(
                                "needle", null, null, null, null, null, null, null))) {
            assertThat(output.isFailed()).isTrue();
            assertThat(output.errorCode()).isEqualTo("WORKSPACE_NOT_READY");
            assertThat(output.text())
                    .contains("Workspace has not been created yet", "prepare_workspace");
        }
        verify(noWorkspaceSession, never()).ensureLease();
        verify(noWorkspaceSession, never()).ensure();
    }

    @Test
    void missingFileInPopulatedWorkspaceStillReportsNormalNotFound() throws Exception {
        Files.writeString(workspace.resolve("present.txt"), "content\n");
        var tools = tools();

        assertThat(tools.readFile("missing.txt", null, null, null).text())
                .contains("File not found");
        assertThat(tools.findFiles("*.java", null, null).text()).isEqualTo("No files found.");
        assertThat(tools.grepSearch("needle", null, null, null, null, null, null, null).text())
                .isEqualTo("No matches found.");
    }

    @Test
    void firstWriteCreatesMissingWorkspaceDirectoryWithoutStartingSandbox() {
        long missingId = 43L;
        registerWorkspace(missingId);
        Path missing = paths.resolveLocalPath(PROJECT_ID + "/workspaces/" + missingId);
        var writeSession = session(missingId);
        var tools = new CodingTools(ACTOR_ID, PROJECT_ID, writeSession, files);

        assertThat(missing).doesNotExist();
        assertThat(tools.writeFile("src/notes.txt", "hello\n").isOk()).isTrue();

        assertThat(missing.resolve("src/notes.txt")).hasContent("hello\n");
        verify(writeSession).ensureLease();
        verify(writeSession, never()).ensure();
    }

    @Test
    void workspaceRelativePathsWindowsSeparatorsAndNonUtf8FilesAreHandledSafely() throws Exception {
        Files.createDirectories(workspace.resolve("src/test"));
        Files.writeString(workspace.resolve("src/README.md"), "# readme\n");
        Files.writeString(workspace.resolve("src/test/App.java"), "class App {}\n");
        Files.write(workspace.resolve("binary.bin"), new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00});

        var tools = tools();
        assertThat(tools.readFile("src/main/../README.md", null, null, null).text()).isEqualTo("# readme\n");
        assertThat(tools.readFile("src\\test\\App.java", null, null, null).text()).isEqualTo("class App {}\n");

        ToolOutput invalidUtf8Read = tools.readFile("binary.bin", null, null, null);
        assertThat(invalidUtf8Read.isFailed()).isTrue();
        assertThat(invalidUtf8Read.errorCode()).isEqualTo("TOOL_PATH_INVALID");

        ToolOutput invalidUtf8Write = tools.writeFile("binary.bin", "text");
        assertThat(invalidUtf8Write.isFailed()).isTrue();
        assertThat(invalidUtf8Write.errorCode()).isEqualTo("TOOL_PATH_INVALID");

        assertThat(tools.readFile("src/test", null, null, null).errorCode()).isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.writeFile("src/test", "x").errorCode()).isEqualTo("TOOL_PATH_INVALID");
        assertThat(tools.editFile("src/test", List.of(new CodingTools.EditSpec("a", "b"))).errorCode())
            .isEqualTo("TOOL_PATH_INVALID");
    }

    @Test
    void invalidPathsAndArgumentsAreRejectedBeforeContactingSandbox() {
        var tools = tools();
        assertThatThrownBy(() -> tools.readFile("../outside", null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.readFile("C:/Windows", null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.writeFile(".", "x"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.readFile("x", 1, 0, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.readFile("x", 1, 2001, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.readFile("x", 1, 10, -1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.writeFile("x", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.editFile("x", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.editFile("x", List.of()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.editFile("x", Arrays.asList((CodingTools.EditSpec) null)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("edits[0]");
        assertThatThrownBy(() -> tools.editFile("x", List.of(new CodingTools.EditSpec("", "y"))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("edits[0]");
        assertThatThrownBy(
                () ->
                    tools.editFile(
                        "x",
                        List.of(
                            new CodingTools.EditSpec("a", "b"),
                            new CodingTools.EditSpec("c", null))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("edits[1]");
        ToolOutput tooLarge = tools.writeFile("x", "x".repeat(256 * 1024 + 1));
        assertThat(tooLarge.isFailed()).isTrue();
        assertThat(tooLarge.errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        assertThatThrownBy(() -> tools.readFile("x".repeat(1025), null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.findFiles("", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.findFiles("*.java", "../outside", null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.findFiles("*.java", null, 0))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.findFiles("*.java", null, 1001))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.findFiles("x".repeat(513), null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.grepSearch(" ", null, null, null, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                () -> tools.grepSearch("x".repeat(1025), null, null, null, null, null, null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                () -> tools.grepSearch("x", null, null, null, null, "other", null, null))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                () -> tools.grepSearch("x", null, null, null, null, null, 6, null))
            .isInstanceOf(IllegalArgumentException.class);
        verify(session, never()).ensureLease();
        verify(session, never()).ensure();
    }

    private static String readAllViaContinuation(CodingTools tools, String path) {
        StringBuilder assembled = new StringBuilder();
        Integer startLine = null;
        Integer byteOffset = null;
        int prevLine = 0;
        int prevOffset = -1;
        for (int step = 0; step < 20; step++) {
            ToolOutput out = tools.readFile(path, startLine, null, byteOffset);
            assertThat(out.isOk()).isTrue();
            String text = out.text();
            Matcher matcher = CONTINUE_PATTERN.matcher(text);
            if (!matcher.find()) {
                assembled.append(text);
                return assembled.toString();
            }
            assembled.append(stripNotice(text));
            int nextLine = Integer.parseInt(matcher.group(1));
            int nextOffset = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
            assertThat(nextLine > prevLine || (nextLine == prevLine && nextOffset > prevOffset))
                .as("continuation must strictly advance: prev=(%d,%d), next=(%d,%d)", prevLine, prevOffset, nextLine, nextOffset)
                .isTrue();
            prevLine = nextLine;
            prevOffset = nextOffset;
            startLine = nextLine;
            byteOffset = matcher.group(2) == null ? null : nextOffset;
        }
        throw new AssertionError("Continuation did not finish within 20 calls for " + path);
    }

    private static String stripNotice(String text) {
        int noticeStart = text.lastIndexOf("[Output truncated ");
        assertThat(noticeStart).isGreaterThanOrEqualTo(0);
        // 仅当正文不以 \n 结尾时才会额外补一个换行符；若正文原已以 \n 结尾（或 \r\n），则不删除原换行。
        if (noticeStart > 0 && text.charAt(noticeStart - 1) == '\n') {
            boolean midLineNotice = text.substring(noticeStart).contains("byteOffset=");
            if (midLineNotice) {
                return text.substring(0, noticeStart - 1);
            }
        }
        return text.substring(0, noticeStart);
    }
}
