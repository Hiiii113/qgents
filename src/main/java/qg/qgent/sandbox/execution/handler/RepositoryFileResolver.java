package qg.qgent.sandbox.execution.handler;

import org.springframework.stereotype.Component;
import qg.qgent.sandbox.exception.SandboxException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;

/**
 * 将 Agent 提交的仓库相对路径解析为受控本地文件。
 */
@Component
public class RepositoryFileResolver {
    public Path resolveExisting(Path repository, String relativePath) {
        return resolveExistingIfPresent(repository, relativePath)
            .orElseThrow(() -> invalid("File not found"));
    }

    /**
     * 解析已存在路径；不存在时返回空，但路径越界、链接逃逸和非法格式仍明确拒绝。
     */
    public Optional<Path> resolveExistingIfPresent(Path repository, String relativePath) {
        Path candidate = resolve(repository, relativePath);
        try {
            if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.empty();
            }
            Path real = candidate.toRealPath();
            requireInside(real, repository);
            return Optional.of(real);
        } catch (SandboxException exception) {
            throw exception;
        } catch (Exception exception) {
            throw invalid("Unable to resolve file path");
        }
    }

    public Path resolveForWrite(Path repository, String relativePath) {
        Path candidate = resolve(repository, relativePath);
        Path parent = candidate.getParent();
        try {
            if (parent == null) {
                throw invalid("Parent directory is missing or outside the workspace");
            }
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)
                && Files.isSymbolicLink(candidate)) {
                throw invalid("Write target must not be a symbolic link");
            }
            validateExistingChain(repository, parent);
            Files.createDirectories(parent);
            validateExistingChain(repository, parent);
            return parent.resolve(candidate.getFileName());
        } catch (Exception exception) {
            if (exception instanceof SandboxException sandboxException) {
                throw sandboxException;
            }
            throw invalid("Parent directory is missing or outside the workspace");
        }
    }

    private Path resolve(Path repository, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw invalid("File path must be a workspace-relative path");
        }
        try {
            Path relative = Path.of(relativePath);
            if (relative.isAbsolute() || containsParentTraversal(relative)) {
                throw invalid("File path must be a workspace-relative path");
            }
            Path candidate = repository.resolve(relative).normalize();
            requireInside(candidate, repository);
            return candidate;
        } catch (SandboxException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw invalid("File path must be a workspace-relative path");
        }
    }

    private boolean containsParentTraversal(Path path) {
        for (Path segment : path) {
            if ("..".equals(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    private void requireInside(Path path, Path repository) {
        if (!path.startsWith(repository)) {
            throw invalid("File path escapes the workspace boundary");
        }
    }

    /**
     * 在创建缺失目录前逐级检查已存在路径。拒绝任何符号链接，避免 Windows 挂载或 POSIX
     * 工作树上的 realpath 权限差异绕过仓库边界校验。
     */
    private void validateExistingChain(Path repository, Path path) throws IOException {
        Path realRoot = repository.toRealPath();
        Path current = path;
        while (current != null && current.startsWith(repository)) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(current)
                    || !current.toRealPath().equals(realRoot.resolve(repository.relativize(current)))) {
                    throw invalid("Directory path must not contain links");
                }
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw invalid("Parent path segment must be a directory");
                }
            }
            if (current.equals(repository)) {
                return;
            }
            current = current.getParent();
        }
        throw invalid("File path escapes the workspace boundary");
    }

    private SandboxException invalid(String message) {
        return new SandboxException(UNPROCESSABLE_ENTITY, "TOOL_PATH_INVALID", message);
    }
}
