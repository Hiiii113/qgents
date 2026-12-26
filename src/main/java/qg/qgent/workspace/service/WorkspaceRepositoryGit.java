package qg.qgent.workspace.service;

import lombok.RequiredArgsConstructor;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.service.SandboxCommands;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@RequiredArgsConstructor
final class WorkspaceRepositoryGit {
    /**
     * 容器内项目根的固定路径，与 SandboxBindFactory 的挂载目标一致。
     */
    static final String CONTAINER_PROJECT = "/qgents/project";

    private final ProjectDirectoryService directories;
    private final SandboxCommands commands;

    /**
     * 共享 bare 仓库只在缺少 origin 时补齐；已有配置指向其他仓库时如实报冲突，不覆盖。
     */
    void ensureBareRepository(
        Long sandboxWorkspaceId, Long projectId, Long providerRepositoryId, String remoteUrl) {
        Path git = directories.repositoryGit(projectId, providerRepositoryId);
        if (!Files.isDirectory(git.resolve("objects"))) {
            run(
                sandboxWorkspaceId,
                List.of(
                    "git",
                    "init",
                    "--bare",
                    "--quiet",
                    containerGit(providerRepositoryId)),
                Map.of(),
                "无法初始化仓库 Git 数据");
        }
        String origin =
            configValue(
                sandboxWorkspaceId, providerRepositoryId, "remote.origin.url");
        if (origin == null) {
            run(
                sandboxWorkspaceId,
                List.of(
                    "git",
                    "--git-dir=" + containerGit(providerRepositoryId),
                    "config",
                    "remote.origin.url",
                    remoteUrl),
                Map.of(),
                "无法配置仓库 origin");
        } else if (!origin.equals(remoteUrl)) {
            throw new PreparationFailure(
                "共享 Git 数据的 origin 与当前导入仓库不一致：" + origin + "；请先处理该配置（例如仓库改名后重新导入）");
        }
        if (configValue(sandboxWorkspaceId, providerRepositoryId, "remote.origin.fetch")
            == null) {
            run(
                sandboxWorkspaceId,
                List.of(
                    "git",
                    "--git-dir=" + containerGit(providerRepositoryId),
                    "config",
                    "remote.origin.fetch",
                    "+refs/heads/*:refs/remotes/origin/*"),
                Map.of(),
                "无法配置仓库 origin 的 fetch refspec");
        }
    }

    void fetch(
        Long sandboxWorkspaceId, Long providerRepositoryId, String token) {
        run(
            sandboxWorkspaceId,
            List.of(
                "git",
                "--git-dir=" + containerGit(providerRepositoryId),
                "fetch",
                "--quiet",
                "--no-tags",
                "origin",
                "+refs/heads/*:refs/remotes/origin/*"),
            GitHubRepositoryService.gitAuthEnvironment(token),
            "无法从远端获取仓库");
    }

    /**
     * 基线优先级：显式指定 > 远端默认分支。
     */
    String resolveBase(
        Long sandboxWorkspaceId,
        Long providerRepositoryId,
        ProjectRepositoryEntity remote,
        String base) {
        if (base != null && !base.isBlank()) {
            String reference =
                requireCommit(sandboxWorkspaceId, providerRepositoryId, base);
            if (reference == null) {
                reference =
                    requireCommit(
                        sandboxWorkspaceId,
                        providerRepositoryId,
                        "refs/remotes/origin/" + base);
            }
            if (reference == null) throw new PreparationFailure("指定的基线不存在：" + base);
            return reference;
        }
        if (remote.getDefaultBranch() == null || remote.getDefaultBranch().isBlank()) {
            throw new PreparationFailure("仓库没有默认分支信息，请明确指定基线");
        }
        String reference =
            requireCommit(
                sandboxWorkspaceId,
                providerRepositoryId,
                "refs/remotes/origin/" + remote.getDefaultBranch());
        if (reference == null) throw new PreparationFailure("远端默认分支不可用");
        return reference;
    }

    /**
     * 分支已存在时明确失败：检出旧分支会得到与所选基线不同的代码。
     */
    void createWorktree(
        Long sandboxWorkspaceId,
        Long projectId,
        String directory,
        Long providerRepositoryId,
        String branch,
        String commit) {
        requireBranchAvailable(projectId, providerRepositoryId, branch);
        if (branchExists(sandboxWorkspaceId, providerRepositoryId, branch)) {
            throw new PreparationFailure("分支已存在且没有对应工作树：" + branch + "；请改用其他分支名，或先删除该分支后重试");
        }
        String target = CONTAINER_PROJECT + "/workspaces/" + directory + "/" + providerRepositoryId;
        run(
            sandboxWorkspaceId,
            List.of(
                "git",
                "--git-dir=" + containerGit(providerRepositoryId),
                "worktree",
                "add",
                "-b",
                branch,
                target,
                commit),
            Map.of(),
            "无法创建工作树");
    }

    private boolean branchExists(
        Long sandboxWorkspaceId, Long providerRepositoryId, String branch) {
        return requireCommit(
            sandboxWorkspaceId, providerRepositoryId, "refs/heads/" + branch)
            != null;
    }

    /**
     * 分支被其他工作树检出时拒绝，避免切换或覆盖已有工作成果。
     */
    private void requireBranchAvailable(Long projectId, Long providerRepositoryId, String branch) {
        Path worktrees =
            directories.repositoryGit(projectId, providerRepositoryId).resolve("worktrees");
        if (!Files.isDirectory(worktrees)) {
            return;
        }
        try (Stream<Path> entries = Files.list(worktrees)) {
            for (Path entry : entries.toList()) {
                Path head = entry.resolve("HEAD");
                if (Files.isRegularFile(head)
                    && ("ref: refs/heads/" + branch).equals(Files.readString(head).trim())) {
                    throw new PreparationFailure("分支已被其他工作树检出：" + branch);
                }
            }
        } catch (IOException exception) {
            throw new PreparationFailure("无法检查分支占用：" + branch);
        }
    }

    private String configValue(
        Long sandboxWorkspaceId, Long providerRepositoryId, String key) {
        SandboxCommands.CommandResult result =
            commands.git(
                sandboxWorkspaceId,
                List.of(
                    "git",
                    "--git-dir=" + containerGit(providerRepositoryId),
                    "config",
                    "--get",
                    key),
                Map.of());
        if (result.exitCode() != 0) return null;
        String value = result.stdout().trim();
        return value.isEmpty() ? null : value;
    }

    /**
     * 解析引用为提交；引用不存在时返回 null。
     */
    private String requireCommit(
        Long sandboxWorkspaceId, Long providerRepositoryId, String reference) {
        SandboxCommands.CommandResult result =
            commands.git(
                sandboxWorkspaceId,
                List.of(
                    "git",
                    "--git-dir=" + containerGit(providerRepositoryId),
                    "rev-parse",
                    "--verify",
                    "--quiet",
                    reference + "^{commit}"),
                Map.of());
        String sha = result.stdout().trim();
        return result.exitCode() == 0 && !sha.isEmpty() ? sha : null;
    }

    private String containerGit(Long providerRepositoryId) {
        return CONTAINER_PROJECT + "/.git/" + providerRepositoryId + ".git";
    }

    private void run(
        Long sandboxWorkspaceId,
        List<String> command,
        Map<String, String> environment,
        String message) {
        SandboxCommands.CommandResult result =
            commands.git(sandboxWorkspaceId, command, environment);
        if (result.exitCode() != 0) {
            throw new PreparationFailure(message);
        }
    }

    static final class PreparationFailure extends RuntimeException {
        PreparationFailure(String message) {
            super(message);
        }
    }
}
