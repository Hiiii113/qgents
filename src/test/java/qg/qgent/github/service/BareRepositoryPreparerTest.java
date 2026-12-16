package qg.qgent.github.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.storage.ProjectDirectoryService;

class BareRepositoryPreparerTest {
    @TempDir Path root;
    private final Long projectId = 7L;
    private final Long repositoryId = 42L;

    @Test
    void preparesBareRepositoryFromTempDirectoryAndMovesIntoPlace() throws Exception {
        Path source = createSourceRepository();
        ProjectDirectoryService directories = directories();
        var preparer = new BareRepositoryPreparer(directories);
        Path staleTemp = directories.gitRoot(projectId).resolve(repositoryId + ".git.tmp-stale");
        Files.createDirectories(staleTemp);
        Files.writeString(staleTemp.resolve("partial"), "old");

        preparer.prepare(
            projectId, repositoryId, source.toUri().toString(), "token", Duration.ofSeconds(30));

        Path bare = directories.repositoryGit(projectId, repositoryId);
        assertThat(bare.resolve("refs/remotes/origin/main")).exists();
        assertThat(staleTemp).doesNotExist();
        try (var entries = Files.list(bare.getParent())) {
            assertThat(entries.map(path -> path.getFileName().toString()).toList())
                .containsExactly(repositoryId + ".git");
        }
    }

    @Test
    void failedFetchLeavesNoTempOrTargetDirectory() throws Exception {
        ProjectDirectoryService directories = directories();
        var preparer = new BareRepositoryPreparer(directories);
        Path missing = root.resolve("missing-repository");

        assertThatThrownBy(
                () ->
                    preparer.prepare(
                        projectId,
                        repositoryId,
                        missing.toUri().toString(),
                        "token",
                        Duration.ofSeconds(30)))
            .isInstanceOfSatisfying(
                ApiException.class,
                error -> {
                    assertThat(error.code()).isEqualTo("REPOSITORY_FETCH_FAILED");
                    assertThat(error.getMessage()).contains("无法从远端获取仓库");
                });
        Path gitRoot = directories.gitRoot(projectId);
        assertThat(gitRoot.resolve(repositoryId + ".git")).doesNotExist();
        try (var entries = Files.list(gitRoot)) {
            assertThat(entries.toList()).isEmpty();
        }
    }

    @Test
    void expiredTimeoutLeavesNoTempDirectory() throws IOException {
        ProjectDirectoryService directories = directories();
        var preparer = new BareRepositoryPreparer(directories);

        assertThatThrownBy(
                () ->
                    preparer.prepare(
                        projectId,
                        repositoryId,
                        "https://github.com/owner/repo.git",
                        "token",
                        Duration.ZERO))
            .isInstanceOfSatisfying(
                ApiException.class,
                error -> assertThat(error.code()).isEqualTo("REPOSITORY_IMPORT_TIMED_OUT"));
        Path gitRoot = directories.gitRoot(projectId);
        try (var entries = Files.list(gitRoot)) {
            assertThat(entries.toList()).isEmpty();
        }
    }

    private ProjectDirectoryService directories() {
        return new ProjectDirectoryService(root.toString(), root.toString());
    }

    private Path createSourceRepository() throws Exception {
        Path source = root.resolve("source");
        Files.createDirectories(source);
        run(List.of("git", "init", "--quiet", "--initial-branch=main", source.toString()));
        run(List.of("git", "-C", source.toString(), "config", "user.email", "test@example.com"));
        run(List.of("git", "-C", source.toString(), "config", "user.name", "Test"));
        Files.writeString(source.resolve("README.md"), "hello");
        run(List.of("git", "-C", source.toString(), "add", "README.md"));
        run(List.of("git", "-C", source.toString(), "commit", "--quiet", "-m", "init"));
        return source;
    }

    private void run(List<String> command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output =
            new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
    }
}
