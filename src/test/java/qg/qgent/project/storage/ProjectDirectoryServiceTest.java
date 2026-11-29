package qg.qgent.project.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectDirectoryServiceTest {

    @TempDir Path root;

    @Test
    void deleteRemovesProjectDirectoryAndFiles() throws IOException {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());
        Path directory = directories.projectRoot(7L);
        Files.writeString(directory.resolve("memory.md"), "# 约定");
        Files.createDirectories(directory.resolve("workspace/repo"));
        Files.writeString(
                directories.cacheDirectory(directory, "m2").resolve("settings.xml"), "<settings/>");

        directories.delete(7L);

        assertThat(directory).doesNotExist();
        assertThat(root).isEmptyDirectory();
    }

    @Test
    void projectCachesLiveOutsideWorkspacesAndGitData() {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());

        Path cacheRoot = directories.cacheRoot(10L);
        Path mavenCache = directories.cacheDirectory(directories.projectRoot(10L), "m2");

        assertThat(cacheRoot).isEqualTo(root.resolve("10/caches"));
        assertThat(mavenCache).isEqualTo(cacheRoot.resolve("m2"));
        assertThat(mavenCache).isDirectory();
        assertThat(root.resolve("10/workspaces")).doesNotExist();
        assertThat(root.resolve("10/.git")).doesNotExist();
    }

    @Test
    void deleteRepositoryKeepsProjectCaches() throws IOException {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());
        Path cache = directories.cacheRoot(11L).resolve("npm");
        Files.createDirectories(cache);

        directories.deleteRepository(11L, 42L);

        assertThat(cache).isDirectory();
    }

    @Test
    void deleteIgnoresProjectWithoutDirectory() {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());

        directories.delete(8L);

        assertThat(root).isEmptyDirectory();
    }

    @Test
    void deleteRepositoryRejectsDanglingSymlinkInWorkspaceChain() throws IOException {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());
        Path project = directories.projectRoot(9L);
        Path workspaces = project.resolve("workspaces");
        Files.createDirectories(workspaces);
        Path dangling = workspaces.resolve("default");
        try {
            Files.createSymbolicLink(dangling, root.resolve("missing-target"));
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            Assumptions.assumeTrue(false, "当前环境不支持创建符号链接: " + e.getMessage());
        }

        assertThatThrownBy(() -> directories.deleteRepository(9L, 42L))
                .isInstanceOf(UncheckedIOException.class)
                .hasRootCauseMessage("仓库清理路径不能包含链接: " + dangling);
    }
}
