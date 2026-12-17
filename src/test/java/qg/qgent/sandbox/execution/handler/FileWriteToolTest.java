package qg.qgent.sandbox.execution.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.sandbox.exception.SandboxException;

class FileWriteToolTest {
    @TempDir Path repository;

    @Test
    void overwritesExistingFileDirectlyWithoutVersionHash() throws Exception {
        Path file = repository.resolve("example.txt");
        Files.writeString(file, "旧内容", StandardCharsets.UTF_8);
        FileWriteTool tool = tool();

        ToolOutput result = tool.write(repository, "example.txt", "新内容");

        assertTrue(result.isOk());
        assertEquals("新内容", Files.readString(file));
        assertTrue(result.text().contains("Wrote example.txt"));
    }

    @Test
    void reportsUnchangedWhenContentIsIdentical() throws Exception {
        Path file = repository.resolve("example.txt");
        Files.writeString(file, "原内容", StandardCharsets.UTF_8);
        FileWriteTool tool = tool();

        ToolOutput result = tool.write(repository, "example.txt", "原内容");

        assertTrue(result.isOk());
        assertTrue(result.text().contains("No changes to example.txt"));
    }

    @Test
    void createsEmptyNewFileAndReportsCreated() throws Exception {
        FileWriteTool tool = tool();

        ToolOutput result = tool.write(repository, "empty.txt", "");

        assertTrue(result.isOk());
        assertTrue(Files.exists(repository.resolve("empty.txt")));
        assertEquals(0, Files.size(repository.resolve("empty.txt")));
        assertTrue(result.text().contains("Created empty.txt"));
    }

    @Test
    void createsMissingParentDirectories() throws Exception {
        FileWriteTool tool = tool();

        ToolOutput result = tool.write(repository, "src/main/App.java", "class App {}");

        assertTrue(result.isOk());
        assertEquals("class App {}", Files.readString(repository.resolve("src/main/App.java")));
        assertTrue(result.text().contains("Created src/main/App.java"));
    }

    @Test
    void rejectsParentDirectorySymlinkEscapeWhenSupported() throws Exception {
        Path outside = Files.createDirectory(repository.resolve("outside"));
        try {
            Files.createSymbolicLink(repository.resolve("linked"), outside);
        } catch (UnsupportedOperationException
                 | java.io.IOException
                 | SecurityException exception) {
            return;
        }

        FileWriteTool tool = tool();
        SandboxException error =
            assertThrows(
                SandboxException.class,
                () -> tool.write(repository, "linked/escape.txt", "must not escape"));

        assertEquals("TOOL_PATH_INVALID", error.getCode());
        assertFalse(Files.exists(outside.resolve("escape.txt")));
    }

    @Test
    void rejectsOverwritingNonUtf8ExistingFile() throws Exception {
        Path file = repository.resolve("binary.dat");
        Files.write(file, new byte[] {(byte) 0xFF, (byte) 0xFE});
        FileWriteTool tool = tool();

        SandboxException error =
            assertThrows(SandboxException.class, () -> tool.write(repository, "binary.dat", "text"));

        assertEquals("TOOL_PATH_INVALID", error.getCode());
        assertEquals(2, Files.size(file));
    }

    @Test
    void atomicReplacementPreservesOwnershipAndPermissions() throws Exception {
        assumeTrue(Files.getFileAttributeView(repository, PosixFileAttributeView.class) != null);
        Path file = repository.resolve("example.txt");
        Files.writeString(file, "old", StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(
            file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        Object uidBefore = Files.getAttribute(file, "unix:uid");
        Object gidBefore = Files.getAttribute(file, "unix:gid");

        tool().write(repository, "example.txt", "new");

        assertEquals(uidBefore, Files.getAttribute(file, "unix:uid"));
        assertEquals(gidBefore, Files.getAttribute(file, "unix:gid"));
        assertEquals(
            Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(file));
    }

    @Test
    void newFilesReceiveReadableDefaultPermissions() throws Exception {
        assumeTrue(Files.getFileAttributeView(repository, PosixFileAttributeView.class) != null);

        tool().write(repository, "new.txt", "content");

        assertEquals(
            Set.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.OTHERS_READ),
            Files.getPosixFilePermissions(repository.resolve("new.txt")));
    }

    private FileWriteTool tool() {
        return new FileWriteTool(new RepositoryFileResolver());
    }
}
