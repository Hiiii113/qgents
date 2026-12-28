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
                directories.cacheRoot(directory).resolve("gitconfig"), "[user]");

        directories.delete(7L);

        assertThat(directory).doesNotExist();
        assertThat(root).isEmptyDirectory();
    }

    @Test
    void gitConfigLivesOutsideWorkspacesAndGitData() {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());

        Path cacheRoot = directories.cacheRoot(10L);

        assertThat(cacheRoot).isEqualTo(root.resolve("10/caches"));
        assertThat(cacheRoot).isEmptyDirectory();
        assertThat(root.resolve("10/workspaces")).doesNotExist();
        assertThat(root.resolve("10/.git")).doesNotExist();
    }

    @Test
    void deleteRepositoryKeepsGitConfig() throws IOException {
        ProjectDirectoryService directories =
                new ProjectDirectoryService(root.toString(), root.toString());
        Path config = directories.cacheRoot(11L).resolve("gitconfig");
        Files.writeString(config, "[user]");

        directories.deleteRepository(11L, 42L);

        assertThat(config).hasContent("[user]");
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
