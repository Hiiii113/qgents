package qg.qgent.sandbox.runtime;

import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Volume;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static qg.qgent.project.storage.ProjectDirectoryService.CONTAINER_SKILLS_ROOT;

/**
 * 挂载项目共享 Git 数据、Skill 目录、当前 Workspace 和可选的 Git 默认身份配置。
 * <p>
 * 其他 Workspace 的普通工作文件不挂载；共享 Git 数据是同一项目各 worktree 的既定共同存储，
 * 不能据此宣称 Workspace 之间是互相独立的 Git 仓库或严格安全隔离。
 */
@Component
@RequiredArgsConstructor
public class SandboxBindFactory {
    /** 项目目录内的 Git 回退身份文件。 */
    static final String GIT_CONFIG_FILE = "gitconfig";
    /** 容器内的 Git 回退身份配置路径，通过 GIT_CONFIG_SYSTEM 使用。 */
    static final String CONTAINER_GIT_CONFIG = "/qgents/gitconfig";

    private final WorkspacePathResolver paths;
    private final SandboxProperties properties;

    public List<Bind> create(SandboxAllocation allocation) {
        String key = allocation.getWorkspaceStorageKey();
        // resolveDockerHostGit 返回 <项目根>/.git，父目录即项目根。
        Path gitRoot = paths.resolveDockerHostGit(key);
        Path cacheRoot = gitRoot.getParent().resolve(ProjectDirectoryService.CACHE_DIRECTORY);
        List<Bind> binds = new ArrayList<>();
        binds.add(new Bind(
            gitRoot.toString(),
            new Volume("/qgents/project/.git"),
            AccessMode.rw));
        binds.add(new Bind(
            paths.resolveDockerHost(key).toString(),
            new Volume("/qgents/project/" + paths.relativeDirectory(key)),
            AccessMode.rw));
        binds.add(new Bind(
            paths.resolveDockerHost(key).toString(),
            new Volume("/workspace"),
            AccessMode.rw));
        binds.add(new Bind(
            paths.resolveDockerHostSkills(key).toString(),
            new Volume(CONTAINER_SKILLS_ROOT),
            AccessMode.rw));
        if (properties.hasGitIdentity()) {
            // 只读挂载，避免沙箱内命令改写下一次容器使用的默认身份。
            binds.add(new Bind(
                cacheRoot.resolve(GIT_CONFIG_FILE).toString(),
                new Volume(CONTAINER_GIT_CONFIG),
                AccessMode.ro));
        }
        return List.copyOf(binds);
    }
}
