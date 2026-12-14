package qg.qgent.sandbox.tool;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.handler.*;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.service.*;
import qg.qgent.workspace.service.WorkSession;

/** 从文件工具公共入口验证真实文件读写，不依赖沙箱进程。 */
class CodingToolsTest {
    private static final Pattern CONTINUE_PATTERN =
        Pattern.compile("Continue with startLine=(\\d+)(?:, byteOffset=(\\d+))?\\.");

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
        files =
            new SandboxFiles(
                sessions,
                paths,
                new FileReadTool(resolver),
                new FileWriteTool(resolver, properties),
                new FileEditTool(resolver, properties));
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
    void exposesStructuredEnglishReadWriteEditWithoutVersionArguments() {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools());
        assertThat(registry.callbacks())
            .extracting(callback -> callback.name())
            .containsExactlyInAnyOrder("read_file", "write_file", "edit_file");
        assertThat(registry.callbacks()).allSatisfy(callback -> {
            assertThat(callback.structured()).isTrue();
            assertThat(callback.description()).doesNotContainPattern("[\\u4e00-\\u9fff]");
            assertThat(callback.inputSchema())
                .doesNotContain("expectedHash", "sha256")
                .doesNotContainPattern("[\\u4e00-\\u9fff]");
            assertThat(callback.parallel("{}")).isEqualTo(callback.name().equals("read_file"));
        });
        assertThat(
            registry.callbacks().stream()
                .filter(c -> c.name().equals("read_file"))
                .findFirst()
                .orElseThrow()
                .inputSchema())
            .contains("startLine", "lineCount", "byteOffset");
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
        ToolOutput firstEdit = tools.editFile("app.txt", "target-line", "updated-line", null);
        assertThat(firstEdit.isOk()).isTrue();
        assertThat(firstEdit.text()).isEqualTo("Edited app.txt.");
        assertThat(workspace.resolve("app.txt")).hasContent("header\nkeep-me\nupdated-line\nfooter\n");

        // External process modifies another part of the file; editing our untouched section still succeeds
        Files.writeString(workspace.resolve("app.txt"), "EXTERNAL-HEADER\nkeep-me\nupdated-line\nfooter\n");
        ToolOutput secondEdit = tools.editFile("app.txt", "footer", "new-footer", null);
        assertThat(secondEdit.isOk()).isTrue();
        assertThat(workspace.resolve("app.txt"))
            .hasContent("EXTERNAL-HEADER\nkeep-me\nupdated-line\nnew-footer\n");

        // Does not echo replacement text
        String replacement = "- 新行\n".repeat(500);
        ToolOutput largeEdit = tools.editFile("app.txt", "keep-me", replacement, null);
        assertThat(largeEdit.isOk()).isTrue();
        assertThat(largeEdit.text()).isEqualTo("Edited app.txt.").doesNotContain("新行", "\"ok\"");
    }

    @Test
    void editsPreserveCrLfSupportDeletionAndRejectMissingOrAmbiguousMatches() throws Exception {
        Files.writeString(workspace.resolve("x"), "one\r\ntwo\r\nthree\r\n");
        var tools = tools();
        assertThat(tools.editFile("x", "one\ntwo", "ONE\nTWO", null).isOk()).isTrue();
        assertThat(Files.readString(workspace.resolve("x"))).isEqualTo("ONE\r\nTWO\r\nthree\r\n");

        assertThat(tools.editFile("x", "three\n", "", null).isOk()).isTrue();
        assertThat(Files.readString(workspace.resolve("x"))).isEqualTo("ONE\r\nTWO\r\n");

        ToolOutput missing = tools.editFile("x", "nonexistent", "replacement", null);
        assertThat(missing.isFailed()).isTrue();
        assertThat(missing.errorCode()).isEqualTo("EDIT_TEXT_NOT_FOUND");
        assertThat(missing.text()).doesNotContainPattern("[\\u4e00-\\u9fff]");

        Files.writeString(workspace.resolve("dup"), "old old");
        ToolOutput ambiguous = tools.editFile("dup", "old", "new", null);
        assertThat(ambiguous.isFailed()).isTrue();
        assertThat(ambiguous.errorCode()).isEqualTo("EDIT_TEXT_AMBIGUOUS");
        assertThat(workspace.resolve("dup")).hasContent("old old");

        ToolOutput all = tools.editFile("dup", "old", "new", true);
        assertThat(all.isOk()).isTrue();
        assertThat(all.text()).contains("2 replacements");
        assertThat(workspace.resolve("dup")).hasContent("new new");
    }

    @Test
    void switchingWorkspaceOperatesOnSelectedWorkspaceWithoutAffectingPreviousOne() throws Exception {
        Path other = workspace(3L);
        Files.writeString(workspace.resolve("x"), "first");
        Files.writeString(other.resolve("x"), "other");
        var selected = new AtomicReference<>(1L);
        var session = mock(WorkSession.class);
        when(session.ensure()).thenAnswer(invocation -> selected.get());
        var tools = new CodingTools(session, files);

        assertThat(tools.readFile("x", null, null, null).text()).isEqualTo("first");
        selected.set(3L);
        assertThat(tools.readFile("x", null, null, null).text()).isEqualTo("other");
        assertThat(tools.editFile("x", "other", "edited-other", null).isOk()).isTrue();
        assertThat(tools.writeFile("y", "created-in-other").isOk()).isTrue();

        assertThat(other.resolve("x")).hasContent("edited-other");
        assertThat(other.resolve("y")).hasContent("created-in-other");
        assertThat(workspace.resolve("x")).hasContent("first");
        assertThat(workspace.resolve("y")).doesNotExist();
    }

    @Test
    void unavailableSandboxFailsMutationsAndRethrowsForReads() throws Exception {
        Files.writeString(workspace.resolve("x"), "old");
        var tools = tools();
        when(sessions.require(1L)).thenThrow(new IllegalStateException("Sandbox unavailable"));

        ToolOutput edit = tools.editFile("x", "old", "new", null);
        assertThat(edit.isFailed()).isTrue();
        assertThat(edit.errorCode()).isEqualTo("TOOL_FAILED");

        ToolOutput write = tools.writeFile("y", "new");
        assertThat(write.isFailed()).isTrue();
        assertThat(write.errorCode()).isEqualTo("TOOL_FAILED");

        assertThatThrownBy(() -> tools.readFile("x", null, null, null))
            .hasMessageContaining("Sandbox unavailable");
        assertThat(workspace.resolve("x")).hasContent("old");
        assertThat(workspace.resolve("y")).doesNotExist();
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
        assertThat(tools.editFile("src/test", "a", "b", null).errorCode()).isEqualTo("TOOL_PATH_INVALID");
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
        assertThatThrownBy(() -> tools.editFile("x", "", "", null))
            .isInstanceOf(IllegalArgumentException.class);
        ToolOutput tooLarge = tools.writeFile("x", "x".repeat(256 * 1024 + 1));
        assertThat(tooLarge.isFailed()).isTrue();
        assertThat(tooLarge.errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        verifyNoInteractions(sessions);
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
