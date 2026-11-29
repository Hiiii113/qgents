package qg.qgent.sandbox.tool;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.handler.*;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.service.*;
import qg.qgent.workspace.service.WorkSession;

/** 从文件工具公共入口验证真实文件读写，不依赖沙箱进程。 */
class CodingToolsTest {
    @TempDir Path root;
    private final SandboxSessionManager sessions = mock(SandboxSessionManager.class);
    private final UUID sandboxId = UUID.randomUUID();
    private SandboxFiles files;
    private WorkspacePathResolver paths;
    private Path workspace;

    @BeforeEach
    void setUp() {
        paths = new WorkspacePathResolver(new ProjectDirectoryService(root.toString(), root.toString()));
        var resolver = new RepositoryFileResolver();
        var properties = new SandboxProperties();
        files = new SandboxFiles(sessions, paths, new FileReadTool(resolver), new FileWriteTool(resolver, properties), new FileEditTool(resolver, properties));
        workspace = workspace(1L);
    }

    private Path workspace(Long id) {
        String key = id + "/workspaces/default";
        when(sessions.require(id)).thenReturn(new SandboxSession(2L, id, sandboxId, key));
        return paths.resolveLocal(key);
    }

    private CodingTools tools() {
        var session = mock(WorkSession.class);
        when(session.ensure()).thenReturn(1L);
        return new CodingTools(session, files);
    }

    @Test
    void exposesOnlyReadWriteEditWithoutVersionArguments() {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools());
        assertThat(registry.callbacks()).extracting(callback -> callback.name())
            .containsExactlyInAnyOrder("read_file", "write_file", "edit_file");
        assertThat(registry.callbacks()).allSatisfy(callback -> {
            assertThat(callback.inputSchema()).doesNotContain("expectedHash");
            assertThat(callback.parallel("{}")).isEqualTo(callback.name().equals("read_file"));
        });
        assertThat(registry.callbacks().stream().filter(c -> c.name().equals("read_file")).findFirst().orElseThrow().inputSchema())
            .contains("startLine", "lineCount");
    }

    @Test
    void readWindowsLargeFilesAndPreservesActualLineMetadata() throws Exception {
        Files.writeString(workspace.resolve("large.txt"), ("a".repeat(80) + "\r\n").repeat(2000));
        var result = tools().readFile("large.txt", 1500, 2);
        assertThat(result).containsEntry("totalLines", 2000).containsEntry("nextLine", 1502).containsEntry("newlineStyle", "CRLF").containsEntry("truncated", true);
        assertThat((List<Map<String, Object>>) result.get("lines")).hasSize(2).first().satisfies(line -> assertThat(line).containsEntry("number", 1500));
        assertThat(result.get("sha256")).isEqualTo(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(workspace.resolve("large.txt")))));
        Files.writeString(workspace.resolve("empty"), "");
        Files.writeString(workspace.resolve("newline"), "\n");
        assertThat(tools().readFile("empty", null, null)).containsEntry("totalLines", 0).containsEntry("lines", List.of());
        assertThat(tools().readFile("newline", null, null)).containsEntry("totalLines", 1).containsEntry("endsWithNewline", true);
    }

    @Test
    void capsLargeLineAndSignalsTruncation() throws Exception {
        Files.writeString(workspace.resolve("big"), "x".repeat(200000));
        var result = tools().readFile("big", null, null);
        assertThat(result).containsEntry("truncated", true);
        assertThat(((Map<?, ?>) ((List<?>) result.get("lines")).getFirst()).get("text").toString()).hasSize(4000);
    }

    @Test
    void createReadWriteAndEditKeepObservedVersionsInSync() throws Exception {
        var tools = tools();
        assertThat(tools.writeFile("src/notes.txt", "one\ntwo\n")).containsEntry("changed", true);
        assertThat(tools.writeFile("src/notes.txt", "one\ntwo\nthree\n")).containsEntry("changed", true);
        assertThat(tools.readFile("src/notes.txt", null, null)).containsEntry("totalLines", 3);
        assertThat(tools.editFile("src/notes.txt", "three", "four", null)).containsEntry("changed", true);
        assertThat(tools.editFile("src/notes.txt", "two", "TWO", null)).containsEntry("changed", true);
        assertThat(workspace.resolve("src/notes.txt")).hasContent("one\nTWO\nfour\n");
    }

    @Test
    void editReturnsOnlyPathVersionAndChangeWithoutEchoingText() throws Exception {
        Files.writeString(workspace.resolve("notes.txt"), "one\ntwo\n");
        var tools = tools();
        tools.readFile("notes.txt", null, null);
        String replacement = "- 新行\n".repeat(500);
        var result = tools.editFile("notes.txt", "two", replacement, null);
        assertThat(result).containsOnlyKeys("ok", "path", "sha256", "changed")
            .containsEntry("ok", true).containsEntry("path", "notes.txt").containsEntry("changed", true);
        assertThat((String) result.get("sha256")).hasSize(64);
        assertThat(workspace.resolve("notes.txt")).hasContent("one\n" + replacement + "\n");
    }

    @Test
    void unobservedFileIsNotOverwrittenAndHiddenFileCanBeCreated() throws Exception {
        Files.writeString(workspace.resolve("keep.txt"), "keep");
        var tools = tools();
        assertThat(tools.writeFile("keep.txt", "new")).containsEntry("errorCode", "FILE_ALREADY_EXISTS");
        assertThat(workspace.resolve("keep.txt")).hasContent("keep");
        assertThat(tools.writeFile("./.gitignore", "build")).containsEntry("changed", true);
        assertThat(workspace.resolve(".gitignore")).hasContent("build");
        assertThat(tools().writeFile(".gitignore", "new")).containsEntry("errorCode", "FILE_ALREADY_EXISTS");
    }

    @Test
    void editRequiresReadAndExternalChangesRejectBothMutations() throws Exception {
        Files.writeString(workspace.resolve("x"), "old");
        var tools = tools();
        assertThat(tools.editFile("x", "old", "new", null)).containsEntry("errorCode", "FILE_NOT_READ");
        tools.readFile("x", null, null);
        Files.writeString(workspace.resolve("x"), "changed");
        assertThat(tools.writeFile("x", "next")).containsEntry("errorCode", "FILE_HASH_MISMATCH");
        assertThat(tools.editFile("x", "changed", "next", null)).containsEntry("errorCode", "FILE_HASH_MISMATCH");
        assertThat(workspace.resolve("x")).hasContent("changed");
        tools.readFile("x", null, null);
        assertThat(tools.editFile("x", "changed", "next", null)).containsEntry("ok", true);
        assertThat(workspace.resolve("x")).hasContent("next");
    }

    @Test
    void readThenDeleteEmptyFileDoesNotRecreateItOnReplacement() throws Exception {
        Files.writeString(workspace.resolve("empty"), "");
        var tools = tools();
        tools.readFile("empty", null, null);
        Files.delete(workspace.resolve("empty"));
        assertThat(tools.writeFile("empty", "new")).containsEntry("ok", false);
        assertThat(workspace.resolve("empty")).doesNotExist();
    }

    @Test
    void editsPreserveCrLfSupportDeletionAndRejectAmbiguousMatches() throws Exception {
        Files.writeString(workspace.resolve("x"), "one\r\ntwo\r\nthree\r\n");
        var tools = tools();
        tools.readFile("x", null, null);
        assertThat(tools.editFile("x", "one\ntwo", "ONE\nTWO", null)).containsEntry("ok", true);
        assertThat(Files.readString(workspace.resolve("x"))).isEqualTo("ONE\r\nTWO\r\nthree\r\n");
        assertThat(tools.editFile("x", "three\n", "", null)).containsEntry("ok", true);
        assertThat(Files.readString(workspace.resolve("x"))).isEqualTo("ONE\r\nTWO\r\n");
        Files.writeString(workspace.resolve("dup"), "old old");
        tools.readFile("dup", null, null);
        assertThat(tools.editFile("dup", "old", "new", null)).containsEntry("errorCode", "EDIT_TEXT_AMBIGUOUS");
        assertThat(workspace.resolve("dup")).hasContent("old old");
        assertThat(tools.editFile("dup", "old", "new", true)).containsEntry("ok", true);
        assertThat(workspace.resolve("dup")).hasContent("new new");
    }

    @Test
    void switchingWorkspaceInvalidatesObservedVersions() throws Exception {
        Path other = workspace(3L);
        Files.writeString(other.resolve("x"), "other");
        Files.writeString(workspace.resolve("x"), "first");
        var selected = new AtomicReference<>(1L);
        var session = mock(WorkSession.class);
        when(session.ensure()).thenAnswer(invocation -> selected.get());
        var tools = new CodingTools(session, files);
        tools.readFile("x", null, null);
        selected.set(3L);
        assertThat(tools.editFile("x", "other", "changed", null)).containsEntry("errorCode", "FILE_NOT_READ");
        assertThat(tools.writeFile("x", "changed")).containsEntry("errorCode", "FILE_ALREADY_EXISTS");
        assertThat(other.resolve("x")).hasContent("other");
    }

    @Test
    void unavailableSandboxFailsMutationsAndRethrowsForReads() throws Exception {
        Files.writeString(workspace.resolve("x"), "old");
        var tools = tools();
        tools.readFile("x", null, null);
        when(sessions.require(1L)).thenThrow(new IllegalStateException("Sandbox 不可用"));
        assertThat(tools.editFile("x", "old", "new", null)).containsEntry("errorCode", "TOOL_FAILED");
        assertThat(tools.writeFile("y", "new")).containsEntry("errorCode", "TOOL_FAILED");
        assertThatThrownBy(() -> tools.readFile("x", null, null)).hasMessageContaining("Sandbox 不可用");
        assertThat(workspace.resolve("x")).hasContent("old");
        assertThat(workspace.resolve("y")).doesNotExist();
    }

    @Test
    void workspaceRelativePathsAndWindowsSeparatorsAreNormalized() throws Exception {
        Files.createDirectories(workspace.resolve("src/test"));
        Files.writeString(workspace.resolve("src/README.md"), "# readme\n");
        Files.writeString(workspace.resolve("src/test/App.java"), "class App {}\n");
        var tools = tools();
        assertThat(tools.readFile("src/main/../README.md", null, null)).containsEntry("path", "src/README.md");
        assertThat(tools.readFile("src\\test\\App.java", null, null)).containsEntry("path", "src/test/App.java");
    }

    @Test
    void invalidPathsAndArgumentsAreRejectedBeforeContactingSandbox() {
        var tools = tools();
        assertThatThrownBy(() -> tools.readFile("../outside", null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.readFile("C:/Windows", null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.writeFile(".", "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.readFile("x", 1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.writeFile("x", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.editFile("x", "", "", null)).isInstanceOf(IllegalArgumentException.class);
        assertThat(tools.writeFile("x", "x".repeat(256 * 1024 + 1))).containsEntry("errorCode", "TOOL_ARGUMENT_INVALID");
        verifyNoInteractions(sessions);
    }
}
