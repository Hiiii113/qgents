package qg.qgent.workspace.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import qg.qgent.project.storage.ProjectDirectoryService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static qg.qgent.workspace.service.WorkspaceRepositoryGit.CONTAINER_PROJECT;

@RequiredArgsConstructor
final class WorkspaceRepositoryFiles {
    static final String READY = "READY";
    static final String FAILED = "FAILED";
    private static final String MISSING = "MISSING";

    private final ProjectDirectoryService directories;
    private final ObjectMapper json;

    /**
     * 按磁盘上的 .git 指针与共享元数据核对工作树，不依赖曾经成功的命令。
     * 普通 git init/clone 出来的仓库 .git 是目录，元数据就在该目录内。
     */
    Worktree inspect(Long projectId, Path worktree) {
        if (!Files.isDirectory(worktree)) {
            return new Worktree(null, null, MISSING);
        }
        Path pointer = worktree.resolve(".git");
        if (Files.isDirectory(pointer)) {
            // 刚 init、尚无提交时没有 refs，但仓库存在：head 为 null，branch 仍取 HEAD 的分支名
            return Files.isRegularFile(pointer.resolve("HEAD"))
                ? new Worktree(branch(pointer), readHead(pointer, pointer), READY)
                : new Worktree(null, null, FAILED);
        }
        if (!Files.isRegularFile(pointer)) {
            return new Worktree(null, null, MISSING);
        }
        try {
            String content = Files.readString(pointer).trim();
            if (!content.startsWith("gitdir:")) {
                return new Worktree(null, null, FAILED);
            }
            Path metadata = hostPath(projectId, content.substring("gitdir:".length()).trim());
            if (metadata == null || !Files.isDirectory(metadata)) {
                return new Worktree(null, null, MISSING);
            }
            String head = readHead(metadata, commonDir(metadata));
            return head == null
                ? new Worktree(null, null, FAILED)
                : new Worktree(branch(metadata), head, READY);
        } catch (IOException exception) {
            return new Worktree(null, null, FAILED);
        }
    }

    private Path commonDir(Path metadata) {
        try {
            Path common = metadata.resolve("commondir");
            return Files.isRegularFile(common)
                ? metadata.resolve(Files.readString(common).trim()).normalize()
                : metadata.getParent().getParent();
        } catch (IOException exception) {
            return metadata.getParent().getParent();
        }
    }

    private String branch(Path metadata) {
        try {
            String head = Files.readString(metadata.resolve("HEAD")).trim();
            return head.startsWith("ref: refs/heads/")
                ? head.substring("ref: refs/heads/".length())
                : null;
        } catch (IOException exception) {
            return null;
        }
    }

    /**
     * HEAD 指向的分支提交；分离 HEAD 时直接使用 HEAD 中的提交。linked worktree 的 refs 在共享目录里。
     */
    private String readHead(Path headDir, Path gitDir) {
        try {
            String head = Files.readString(headDir.resolve("HEAD")).trim();
            if (!head.startsWith("ref: ")) {
                return head.matches("[0-9a-f]{40,64}") ? head : null;
            }
            String reference = head.substring("ref: ".length());
            Path refFile = gitDir.resolve(reference);
            if (Files.isRegularFile(refFile)) {
                return Files.readString(refFile).trim();
            }
            Path packed = gitDir.resolve("packed-refs");
            if (Files.isRegularFile(packed)) {
                for (String line : Files.readAllLines(packed)) {
                    if (line.endsWith(" " + reference)) {
                        return line.substring(0, line.indexOf(' '));
                    }
                }
            }
            return null;
        } catch (IOException exception) {
            return null;
        }
    }

    /**
     * 容器内项目路径映射回宿主机路径；不认识的路径返回 null。
     */
    private Path hostPath(Long projectId, String containerPath) {
        String prefix = CONTAINER_PROJECT + "/";
        if (!containerPath.startsWith(prefix)) {
            return null;
        }
        return directories
            .projectRootPath(projectId)
            .resolve(containerPath.substring(prefix.length()))
            .normalize();
    }

    List<Path> untrackedRepositories(Path workspaceRoot, Set<Long> managed) {
        try (Stream<Path> entries = Files.list(workspaceRoot)) {
            return entries.filter(Files::isDirectory)
                .filter(path -> !managed.contains(parseId(path.getFileName().toString())))
                .filter(path -> Files.exists(path.resolve(".git")))
                .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                .toList();
        } catch (IOException exception) {
            throw new IllegalStateException("无法读取 Workspace 目录", exception);
        }
    }

    private Long parseId(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    Map<Long, State> readStates(Long projectId, String directory) {
        Path root = directories.repositoryStatesPath(projectId, directory);
        Map<Long, State> result = new LinkedHashMap<>();
        if (!Files.isDirectory(root)) {
            return result;
        }
        try (Stream<Path> entries = Files.list(root)) {
            List<Path> sorted =
                entries
                    .sorted(Comparator.comparing(entry -> entry.getFileName().toString()))
                    .toList();
            for (Path entry : sorted) {
                String fileName = entry.getFileName().toString();
                if (!fileName.endsWith(".json")) continue;
                Long id = parseId(fileName.substring(0, fileName.length() - ".json".length()));
                if (id == null) continue;
                try {
                    result.put(id, json.readValue(entry.toFile(), State.class));
                } catch (IOException exception) {
                    result.put(id, new State(id, id.toString(), null, null, null, FAILED));
                }
            }
        } catch (IOException exception) {
            throw new IllegalStateException("无法读取仓库准备记录", exception);
        }
        return result;
    }

    void writeState(Long projectId, String directory, State state) {
        Path file = directories.repositoryState(projectId, directory, state.providerRepositoryId());
        try {
            Files.createDirectories(file.getParent());
            Path temp = Files.createTempFile(file.getParent(), ".state", ".tmp");
            json.writeValue(temp.toFile(), state);
            Files.move(
                temp,
                file,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException exception) {
            throw new IllegalStateException("无法保存仓库准备记录", exception);
        }
    }

    record State(
        Long providerRepositoryId,
        String name,
        String path,
        String baseCommit,
        String branch,
        String state) {
    }

    record Worktree(String branch, String head, String state) {
    }
}
