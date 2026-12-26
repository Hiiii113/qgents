package qg.qgent.workspace.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.service.WorkspaceRepositoryFiles.State;
import qg.qgent.workspace.service.WorkspaceRepositoryFiles.Worktree;
import qg.qgent.workspace.service.WorkspaceRepositoryGit.PreparationFailure;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static qg.qgent.workspace.service.WorkspaceRepositoryFiles.FAILED;
import static qg.qgent.workspace.service.WorkspaceRepositoryFiles.READY;

/**
 * 按需为 Workspace 准备仓库工作树。
 * <p>
 * 同一项目同一仓库只有一份 bare Git 数据（{@code .git/<providerRepositoryId>.git}），
 * 每个 Workspace 在其中注册一个 worktree。Git 命令都在沙箱内以规范容器路径执行，
 * 使 worktree 的 {@code .git} 指针和共享元数据在沙箱重启后依然有效；后端只在宿主机上
 * 建目录、读写准备记录并核对 worktree 实际状态。
 */
@Service
public class WorkspaceRepositoryService {
    /**
     * 创建工作区时尚未开始准备的仓库；只出现在创建结果里。
     */
    public static final String NOT_STARTED = "NOT_STARTED";

    private final ProjectDirectoryService directories;
    private final ProjectRepositoryMapper importedRepositories;
    private final GitHubRepositoryService github;
    private final WorkspaceOperationLock locks;
    private final WorkspaceRepositoryFiles repositoryFiles;
    private final WorkspaceRepositoryGit git;

    public WorkspaceRepositoryService(
        ProjectDirectoryService directories,
        ProjectRepositoryMapper importedRepositories,
        GitHubRepositoryService github,
        SandboxCommands commands,
        WorkspaceOperationLock locks,
        ObjectMapper json) {
        this.directories = directories;
        this.importedRepositories = importedRepositories;
        this.github = github;
        this.locks = locks;
        this.repositoryFiles = new WorkspaceRepositoryFiles(directories, json);
        this.git = new WorkspaceRepositoryGit(directories, commands);
    }

    /**
     * 截断提交哈希为 7 位短 HEAD；为空时返回 null。
     */
    public static String shortHead(String head) {
        if (head == null || head.isBlank()) {
            return null;
        }
        String trimmed = head.trim();
        return trimmed.length() > 7 ? trimmed.substring(0, 7) : trimmed;
    }

    /**
     * 仓库标识、展示名或本地身份、工作树路径、当前分支与 HEAD、状态。
     */
    public record RepositoryView(
        String providerRepositoryId,
        String name,
        String path,
        String branch,
        String head,
        String state,
        boolean managed,
        boolean imported) {

        /**
         * 格式化已就绪仓库的简洁单行摘要（path、可选展示名、branch、7 位短 HEAD）。
         */
        public String formatPrepared() {
            StringBuilder line = new StringBuilder();
            line.append("path=").append(path);
            if (name != null && !name.isBlank() && !name.equals(path)) {
                line.append(" (").append(name).append(')');
            }
            String effectiveBranch =
                branch != null && !branch.isBlank() ? branch : "(detached)";
            String shortHead = shortHead(head);
            line.append(", branch=").append(effectiveBranch);
            line.append(", head=").append(shortHead == null ? "none" : shortHead);
            return line.toString();
        }
    }

    /**
     * 一次准备的结果；失败时 state 为 FAILED 并带 error，不隐藏已完成的部分。
     * 复用既有工作树时 baseCommit 是原创建基线，head 是当前提交，note 说明指定参数是否被忽略。
     */
    public record Preparation(
        String providerRepositoryId,
        String name,
        String path,
        String baseCommit,
        String head,
        String branch,
        String state,
        String error,
        String note) {
    }

    /**
     * 只读列出 Workspace 内实际存在的仓库，包括由命令创建、不受管理的 Git 仓库；不创建缺失目录。
     */
    public List<RepositoryView> list(Long projectId, WorkspaceEntity workspace) {
        String directory = WorkspaceService.directoryName(workspace);
        Path workspaceRoot = directories.workspacePath(projectId, directory);
        Map<Long, ProjectRepositoryEntity> imported = imported(projectId);
        Map<Long, State> states = repositoryFiles.readStates(projectId, directory);
        List<RepositoryView> result = new ArrayList<>();
        for (State state : states.values()) {
            ProjectRepositoryEntity remote = imported.get(state.providerRepositoryId());
            Path worktree =
                directories.worktreePath(projectId, directory, state.providerRepositoryId());
            Worktree inspected = repositoryFiles.inspect(projectId, worktree);
            result.add(
                new RepositoryView(
                    state.providerRepositoryId().toString(),
                    remote == null ? state.name() : remote.getFullName(),
                    relative(workspaceRoot, worktree),
                    inspected.branch(),
                    inspected.head(),
                    inspected.state(),
                    true,
                    remote != null));
        }
        if (Files.isDirectory(workspaceRoot)) {
            for (Path candidate : repositoryFiles.untrackedRepositories(workspaceRoot, states.keySet())) {
                Worktree inspected = repositoryFiles.inspect(projectId, candidate);
                result.add(
                    new RepositoryView(
                        null,
                        candidate.getFileName().toString(),
                        relative(workspaceRoot, candidate),
                        inspected.branch(),
                        inspected.head(),
                        inspected.state(),
                        false,
                        false));
            }
        }
        return result;
    }

    /**
     * 为 Workspace 准备一个仓库 worktree。已就绪的工作树直接复用，不重置、不清理修改。
     * 调用方必须先为该 Workspace 取得沙箱会话。
     */
    public Preparation prepare(
        Long actor,
        Long projectId,
        WorkspaceEntity workspace,
        Long providerRepositoryId,
        String base,
        String branch) {
        String directory = WorkspaceService.directoryName(workspace);
        String path =
            relative(
                directories.workspacePath(projectId, directory),
                directories.worktreePath(projectId, directory, providerRepositoryId));
        return locks.execute(
            projectId + "/repos/" + providerRepositoryId,
            () -> {
                // 先核对导入关系：导入已移除时不能返回“准备成功”，但也不动本地工作树
                ProjectRepositoryEntity remote = imported(projectId).get(providerRepositoryId);
                if (remote == null) {
                    return failed(
                        providerRepositoryId,
                        providerRepositoryId.toString(),
                        path,
                        "仓库未导入当前项目，无法取得远端授权");
                }
                String name = remote.getFullName();
                Worktree existing =
                    repositoryFiles.inspect(
                        projectId,
                        directories.worktreePath(
                            projectId, directory, providerRepositoryId));
                if (READY.equals(existing.state())) {
                    return reused(
                        providerRepositoryId,
                        name,
                        path,
                        existing,
                        repositoryFiles.readStates(projectId, directory).get(providerRepositoryId),
                        base,
                        branch);
                }
                try {
                    return prepareLocked(
                        actor,
                        projectId,
                        workspace,
                        directory,
                        providerRepositoryId,
                        remote,
                        base,
                        branch,
                        name,
                        path);
                } catch (PreparationFailure | ApiException failure) {
                    // 凭证、安装暂停或命令失败：如实记为单仓库失败，不中断同批其他仓库
                    repositoryFiles.writeState(
                        projectId,
                        directory,
                        new State(providerRepositoryId, name, path, null, null, FAILED));
                    return failed(providerRepositoryId, name, path, failure.getMessage());
                }
            });
    }

    private Preparation reused(
        Long providerRepositoryId,
        String name,
        String path,
        Worktree existing,
        State state,
        String base,
        String branch) {
        String note = null;
        if (state == null) {
            note = "已复用现有工作树，但缺少原准备记录，baseCommit 不可用";
        } else if (base != null && !base.isBlank()) {
            note = "已复用现有工作树，指定的 base 未应用；原基线为 " + state.baseCommit();
        } else if (branch != null && !branch.isBlank() && !branch.equals(existing.branch())) {
            note = "已复用现有工作树，指定的 branch 未应用；当前分支为 " + existing.branch();
        }
        return new Preparation(
            providerRepositoryId.toString(),
            name,
            path,
            state == null ? null : state.baseCommit(),
            existing.head(),
            existing.branch(),
            READY,
            null,
            note);
    }

    private Preparation prepareLocked(
        Long actor,
        Long projectId,
        WorkspaceEntity workspace,
        String directory,
        Long providerRepositoryId,
        ProjectRepositoryEntity remote,
        String base,
        String branch,
        String name,
        String path) {
        Long sandboxWorkspaceId = workspace.getId();
        git.ensureBareRepository(
            sandboxWorkspaceId,
            projectId,
            providerRepositoryId,
            "https://github.com/" + remote.getFullName() + ".git");
        String token = github.repositoryTokenByProviderId(actor, projectId, providerRepositoryId);
        git.fetch(sandboxWorkspaceId, providerRepositoryId, token);
        String baseCommit =
            git.resolveBase(sandboxWorkspaceId, providerRepositoryId, remote, base);
        String targetBranch =
            branch == null || branch.isBlank()
                ? generatedBranch(workspace, providerRepositoryId)
                : branch;
        git.createWorktree(
            sandboxWorkspaceId,
            projectId,
            directory,
            providerRepositoryId,
            targetBranch,
            baseCommit);
        Worktree created =
            repositoryFiles.inspect(
                projectId,
                directories.worktree(projectId, directory, providerRepositoryId));
        if (!READY.equals(created.state())) {
            throw new PreparationFailure("worktree 创建后校验失败");
        }
        repositoryFiles.writeState(
            projectId,
            directory,
            new State(
                providerRepositoryId,
                remote.getFullName(),
                path,
                baseCommit,
                targetBranch,
                READY));
        return new Preparation(
            providerRepositoryId.toString(),
            name,
            path,
            baseCommit,
            created.head(),
            created.branch(),
            READY,
            null,
            null);
    }

    private String generatedBranch(WorkspaceEntity workspace, Long providerRepositoryId) {
        return "qgents/ws-" + workspace.getId() + "-repo-" + providerRepositoryId;
    }

    private Preparation failed(Long providerRepositoryId, String name, String path, String error) {
        return new Preparation(
            providerRepositoryId.toString(), name, path, null, null, null, FAILED, error, null);
    }

    private Map<Long, ProjectRepositoryEntity> imported(Long projectId) {
        Map<Long, ProjectRepositoryEntity> result = new LinkedHashMap<>();
        for (ProjectRepositoryEntity repository :
            importedRepositories.selectList(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId))) {
            result.put(repository.getProviderRepositoryId(), repository);
        }
        return result;
    }

    private String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }

}
