package qg.qgent.project.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 项目持久目录：一个项目一个目录，按项目 ID 命名。
 * <p>
 * 目录内 memory.md 是项目记忆，topics/ 保存每个Topic的Topic 记忆，.git/ 保存各仓库共享的 bare Git 数据，
 * workspaces/ 保存每个 Workspace 的普通工作文件（每仓库一个 worktree），
 * caches/ 保存跨沙箱复用的包管理器缓存，与代码和 Git 数据分开放置。
 */
@Component
public class ProjectDirectoryService {
    private static final String REPO_CLEANUP_SYMLINK_ERROR = "仓库清理路径不能包含链接: ";
    private static final String SKILLS_SYMLINK_ERROR = "项目 Skill 路径不能包含链接: ";
    private static final String PROJECT_DELETE_SYMLINK_ERROR = "项目删除路径不能包含链接: ";

    public static final String CACHE_DIRECTORY = "caches";
    public static final String CONTAINER_SKILLS_ROOT = "/qgents/skills";

    private final Path root;
    private final Path dockerHostRoot;

    public ProjectDirectoryService(
        @Value("${app.project.root}") String root,
        @Value("${app.project.docker-host-root}") String dockerHostRoot) {
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.dockerHostRoot = Path.of(dockerHostRoot).toAbsolutePath().normalize();
    }

    /**
     * 项目根目录，不存在时创建；已存在时保留原有文件。
     */
    public Path projectRoot(Long projectId) {
        return create(projectRootPath(projectId));
    }

    /**
     * 项目根目录路径；仅解析路径，不创建任何目录。
     */
    public Path projectRootPath(Long projectId) {
        return root.resolve(projectId.toString());
    }

    public Path skillsRoot(Long projectId) {
        Path project = projectRootPath(projectId);
        Path skills = skillsRootPath(projectId);
        try {
            if (!checkedDirectory(project, skills, SKILLS_SYMLINK_ERROR)) {
                Files.createDirectories(skills);
                if (!checkedDirectory(project, skills, SKILLS_SYMLINK_ERROR)) {
                    throw new NoSuchFileException(skills.toString());
                }
            }
            return skills.toRealPath();
        } catch (IOException error) {
            throw new IllegalStateException("项目 Skill 目录打开失败: " + skills, error);
        }
    }

    /**
     * 项目 Skill 根目录；仅在已存在且路径无符号链接时返回真实路径，不创建缺失目录。
     */
    public Optional<Path> existingSkillsRoot(Long projectId) {
        Path project = projectRootPath(projectId);
        Path skills = skillsRootPath(projectId);
        try {
            if (!checkedDirectory(project, skills, SKILLS_SYMLINK_ERROR)) {
                return Optional.empty();
            }
            return Optional.of(skills.toRealPath());
        } catch (IOException error) {
            throw new IllegalStateException("项目 Skill 目录打开失败: " + skills, error);
        }
    }

    public Path skillsRootPath(Long projectId) {
        return projectRootPath(projectId).resolve("skills");
    }

    public Path skillDirectory(Long projectId, String directoryName) {
        return skillsRootPath(projectId).resolve(directoryName);
    }

    public Path dockerHostSkillsRoot(Long projectId) {
        return dockerHostProjectRoot(projectId).resolve("skills");
    }

    /**
     * 项目内某个Topic的目录，Topic 记忆等群级文件位于其中；不存在时创建。
     */
    public Path topicRoot(Long projectId, Long topicId) {
        return create(topicRootPath(projectId, topicId));
    }

    /**
     * 项目内某个Topic的目录路径；仅解析路径，不创建任何目录。
     */
    public Path topicRootPath(Long projectId, Long topicId) {
        return projectRootPath(projectId).resolve("topics").resolve(topicId.toString());
    }

    /**
     * 项目共享 Git 数据目录，不存在时创建。
     */
    public Path gitRoot(Long projectId) {
        return create(gitRootPath(projectId));
    }

    /**
     * 项目共享 Git 数据目录路径；仅解析路径，不创建任何目录。
     */
    public Path gitRootPath(Long projectId) {
        return projectRootPath(projectId).resolve(".git");
    }

    /**
     * 单个仓库的 bare Git 数据目录。
     */
    public Path repositoryGit(Long projectId, Long providerRepositoryId) {
        return gitRoot(projectId).resolve(providerRepositoryId + ".git");
    }

    /**
     * Workspace 根目录，不存在时创建。
     */
    public Path workspacesRoot(Long projectId) {
        return create(projectRoot(projectId).resolve("workspaces"));
    }

    /**
     * 项目级包管理器缓存根目录，不存在时创建；容器销毁不会删除，仅随项目删除清理。
     */
    public Path cacheRoot(Long projectId) {
        return cacheRoot(projectRoot(projectId));
    }

    /**
     * 给定项目目录的沙箱 Git 配置目录，不存在时创建。
     * 沙箱运行时从 Workspace 路径反推项目目录，避免重复解析存储键。
     */
    public Path cacheRoot(Path projectRoot) {
        return create(projectRoot.resolve(CACHE_DIRECTORY));
    }

    /**
     * 单个包管理器缓存目录，不存在时创建；name 是内部固定标识，不接受外部输入。
     */
    public Path cacheDirectory(Path projectRoot, String name) {
        return create(cacheRoot(projectRoot).resolve(name));
    }

    /**
     * 单个 Agent 的私有记忆目录；只在写入时创建，不挂载进沙箱。
     */
    public Path agentMemory(Long projectId, Long agentId) {
        return projectRoot(projectId).resolve("agent-memory").resolve(agentId.toString());
    }

    /**
     * 单个 Workspace 的目录，不存在时创建；directoryName 为 Workspace ID。
     */
    public Path workspace(Long projectId, String directoryName) {
        return create(workspacePath(projectId, directoryName));
    }

    /**
     * 单个 Workspace 的目录路径；仅解析路径，不创建任何目录。
     */
    public Path workspacePath(Long projectId, String directoryName) {
        return projectRootPath(projectId).resolve("workspaces").resolve(directoryName);
    }

    /**
     * Workspace 内某仓库的 worktree 路径。
     */
    public Path worktree(Long projectId, String directoryName, Long providerRepositoryId) {
        return workspace(projectId, directoryName).resolve(providerRepositoryId.toString());
    }

    /**
     * Workspace 内某仓库的 worktree 路径；仅解析路径，不创建任何目录。
     */
    public Path worktreePath(Long projectId, String directoryName, Long providerRepositoryId) {
        return workspacePath(projectId, directoryName).resolve(providerRepositoryId.toString());
    }

    /**
     * 受管理仓库准备记录所在目录路径；仅解析路径，不创建任何目录。
     */
    public Path repositoryStatesPath(Long projectId, String directoryName) {
        return gitRootPath(projectId)
            .resolve("qgents")
            .resolve("workspaces")
            .resolve(directoryName);
    }

    /**
     * 受管理仓库的准备记录；位于项目 Git 目录内，不参与 worktree。
     */
    public Path repositoryState(Long projectId, String directoryName, Long providerRepositoryId) {
        return gitRoot(projectId)
            .resolve("qgents")
            .resolve("workspaces")
            .resolve(directoryName)
            .resolve(providerRepositoryId + ".json");
    }

    /**
     * Docker daemon 所在宿主机上同一项目目录的路径，用于创建 bind mount。
     */
    public Path dockerHostProjectRoot(Long projectId) {
        return dockerHostRoot.resolve(projectId.toString());
    }

    public StagedDeletion stageDelete(Long projectId) {
        Path original = projectRootPath(projectId);
        try {
            if (!checkedDirectory(original, original, PROJECT_DELETE_SYMLINK_ERROR)) return null;
            Path staging = Files.createDirectory(root.resolve(".project-delete-" + UUID.randomUUID()));
            Path staged = staging.resolve(original.getFileName());
            try {
                Files.move(original, staged, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException error) {
                try {
                    Files.delete(staging);
                } catch (IOException cleanupError) {
                    error.addSuppressed(cleanupError);
                }
                throw error;
            }
            return new StagedDeletion(original, staging, staged);
        } catch (IOException error) {
            throw new UncheckedIOException("项目目录暂存失败: " + original, error);
        }
    }

    public final class StagedDeletion {
        private final Path original;
        private final Path staging;
        private final Path staged;

        private StagedDeletion(Path original, Path staging, Path staged) {
            this.original = original;
            this.staging = staging;
            this.staged = staged;
        }

        public void restore() throws IOException {
            if (!checkedDirectory(staging, staged, PROJECT_DELETE_SYMLINK_ERROR)) {
                throw new NoSuchFileException(staged.toString());
            }
            if (Files.exists(original, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(original.toString());
            }
            Files.move(staged, original, StandardCopyOption.ATOMIC_MOVE);
            Files.deleteIfExists(staging);
        }

        public void finish() throws IOException {
            if (checkedDirectory(staging, staging, PROJECT_DELETE_SYMLINK_ERROR)) {
                try {
                    deleteContainedEntry(staging, staged, PROJECT_DELETE_SYMLINK_ERROR);
                } catch (DirectoryIteratorException error) {
                    throw error.getCause();
                }
                Files.deleteIfExists(staging);
            }
        }
    }

    /** 解绑时回收所有工作树、准备记录与共享 Git 历史；不创建缺失目录。 */
    public void deleteRepository(Long projectId, Long providerRepositoryId) {
        Path project = root.resolve(projectId.toString());
        try {
            if (!checkedDirectory(project, project)) return;
            List<Path> entries = new ArrayList<>();
            collectWorkspaceEntries(project, project.resolve("workspaces"), providerRepositoryId.toString(), entries);
            collectWorkspaceEntries(project, project.resolve(".git/qgents/workspaces"), providerRepositoryId + ".json", entries);
            Path git = project.resolve(".git");
            if (checkedDirectory(project, git)) entries.add(git.resolve(providerRepositoryId + ".git"));
            // 先检查全部清理目标，异常元数据结构不能导致工作树已删、绑定仍在。
            for (Path entry : entries) {
                checkedDirectory(project, entry.getParent());
                if (Files.exists(entry, LinkOption.NOFOLLOW_LINKS)
                    && (Files.isSymbolicLink(entry)
                        || !entry.toRealPath().equals(project.toRealPath().resolve(project.relativize(entry))))) {
                    throw new IOException("仓库清理目标不能是链接: " + entry);
                }
            }
            for (Path entry : entries) deleteContainedEntry(project, entry, REPO_CLEANUP_SYMLINK_ERROR);
        } catch (IOException e) {
            throw new UncheckedIOException("仓库目录清理失败", e);
        }
    }

    private void collectWorkspaceEntries(Path project, Path parent, String name, List<Path> entries) throws IOException {
        if (!checkedDirectory(project, parent)) return;
        try (DirectoryStream<Path> workspaces = Files.newDirectoryStream(parent)) {
            for (Path workspace : workspaces) {
                if (checkedDirectory(project, workspace)) entries.add(workspace.resolve(name));
            }
        }
    }

    private boolean checkedDirectory(Path project, Path directory) throws IOException {
        return checkedDirectory(project, directory, REPO_CLEANUP_SYMLINK_ERROR);
    }

    private boolean checkedDirectory(Path project, Path directory, String symlinkErrorPrefix) throws IOException {
        Path expectedProject;
        try {
            expectedProject = root.toRealPath().resolve(project.getFileName());
        } catch (NoSuchFileException missing) {
            return false;
        }
        Path current = project;
        if (!checkDirectory(current, project, expectedProject, symlinkErrorPrefix)) return false;
        for (Path part : project.relativize(directory)) {
            if (part.toString().isEmpty()) continue;
            current = current.resolve(part);
            if (!checkDirectory(current, project, expectedProject, symlinkErrorPrefix)) return false;
        }
        return true;
    }

    private boolean checkDirectory(
        Path directory, Path project, Path expectedProject, String symlinkErrorPrefix) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException missing) {
            return false;
        }
        if (attributes.isSymbolicLink()) {
            throw new IOException(symlinkErrorPrefix + directory);
        }
        Path real = directory.toRealPath();
        if (!real.startsWith(expectedProject)
            || !real.equals(expectedProject.resolve(project.relativize(directory)))) {
            throw new IOException(symlinkErrorPrefix + directory);
        }
        if (!attributes.isDirectory()) throw new NotDirectoryException(directory.toString());
        return true;
    }

    private void deleteContainedEntry(Path project, Path entry, String symlinkErrorPrefix) throws IOException {
        checkedDirectory(project, entry.getParent(), symlinkErrorPrefix);
        if (Files.isSymbolicLink(entry)) throw new IOException(symlinkErrorPrefix + entry);
        if (!Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) return;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(project)) {
            if (stream instanceof SecureDirectoryStream<Path> secure) {
                // Linux 上以目录句柄逐级打开，防止校验后父目录被替换成链接。
                try {
                    deleteRelative(secure, project.relativize(entry));
                } catch (NoSuchFileException missing) {
                    // 未准备过的仓库没有本地文件。
                }
            } else {
                Path realProject = project.toRealPath();
                Files.walkFileTree(entry, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) throws IOException {
                        checkedDirectory(project, dir.getParent(), symlinkErrorPrefix);
                        // Windows junction（含悬空 junction）会被遍历器当成目录；只删除链接本身。
                        if (!dir.equals(entry) && isNestedLink(dir, attributes, project, realProject)) {
                            Files.delete(dir);
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        checkedDirectory(project, dir, symlinkErrorPrefix);
                        return FileVisitResult.CONTINUE;
                    }
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                        checkedDirectory(project, file.getParent(), symlinkErrorPrefix);
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }
                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException error) throws IOException {
                        checkedDirectory(project, file.getParent(), symlinkErrorPrefix);
                        // 悬空 Windows junction 在进入 preVisitDirectory 前就会打开目录流失败，直接删链接本身。
                        if (!file.equals(entry)
                            && error instanceof NoSuchFileException
                            && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                            Files.delete(file);
                            return FileVisitResult.CONTINUE;
                        }
                        throw error;
                    }
                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                        if (error != null) throw error;
                        checkedDirectory(project, dir, symlinkErrorPrefix);
                        Files.delete(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
        }
    }

    private boolean isNestedLink(
        Path dir, BasicFileAttributes attributes, Path project, Path realProject) throws IOException {
        if (attributes.isSymbolicLink() || attributes.isOther()) return true;
        try {
            return !dir.toRealPath().equals(realProject.resolve(project.relativize(dir)));
        } catch (NoSuchFileException dangling) {
            return true;
        }
    }

    private void deleteRelative(SecureDirectoryStream<Path> directory, Path relative) throws IOException {
        Path name = relative.getName(0);
        if (relative.getNameCount() > 1) {
            try (SecureDirectoryStream<Path> child = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                deleteRelative(child, relative.subpath(1, relative.getNameCount()));
            }
            return;
        }
        BasicFileAttributes attributes = directory.getFileAttributeView(name, BasicFileAttributeView.class,
            LinkOption.NOFOLLOW_LINKS).readAttributes();
        if (attributes.isDirectory()) {
            try (SecureDirectoryStream<Path> child = directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)) {
                for (Path entry : child) deleteRelative(child, entry.getFileName());
            }
            directory.deleteDirectory(name);
        } else {
            directory.deleteFile(name);
        }
    }

    private Path create(Path directory) {
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new IllegalStateException("项目目录创建失败: " + directory, e);
        }
        return directory;
    }
}
