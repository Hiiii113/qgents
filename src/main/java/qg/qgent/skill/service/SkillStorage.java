package qg.qgent.skill.service;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.skill.dto.SkillFileContentResponse;
import qg.qgent.skill.dto.SkillFileEntry;
import qg.qgent.skill.entity.SkillEntity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static java.nio.file.StandardOpenOption.WRITE;
import static qg.qgent.skill.service.SkillImportArchive.ENTRYPOINT;

@Component
@RequiredArgsConstructor
class SkillStorage {
    private final ProjectDirectoryService directories;

    Path create(Long projectId, String name, Map<String, byte[]> files, Predicate<String> registered)
        throws IOException {
        Path project = directories.projectRoot(projectId);
        requireDirectory(project, project.getParent().toRealPath().resolve(project.getFileName()));
        Path root = directories.skillsRoot(projectId);
        root = requireDirectory(root, project.toRealPath().resolve(root.getFileName()));
        Path directory = reserve(root, name, registered);
        try {
            for (var file : files.entrySet()) {
                Path path = directory.resolve(file.getKey());
                Files.createDirectories(path.getParent());
                Files.write(path, file.getValue(), CREATE_NEW, WRITE);
            }
            return directory;
        } catch (IOException | RuntimeException error) {
            cleanUpAfterFailure(directory, error);
            throw error;
        }
    }

    private Path reserve(Path root, String name, Predicate<String> registered) throws IOException {
        for (int occurrence = 1; ; occurrence++) {
            String candidate = SkillDirectoryNames.fromName(name, occurrence);
            if (!registered.test(candidate)) {
                try {
                    return Files.createDirectory(root.resolve(candidate));
                } catch (FileAlreadyExistsException ignored) {
                    // Unregistered files and directories also reserve their names.
                }
            }
        }
    }

    List<SkillFileEntry> files(SkillEntity skill) {
        return files(requireSkillDirectory(skill.getProjectId(), skill.getDirectoryName()));
    }

    List<SkillFileEntry> files(Path directory) {
        try {
            List<SkillFileEntry> files = new ArrayList<>();
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes)
                    throws IOException {
                    return path.toRealPath().equals(path) ? FileVisitResult.CONTINUE
                        : FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                    if (attributes.isRegularFile()) {
                        String relative = directory.relativize(path).toString().replace('\\', '/');
                        files.add(new SkillFileEntry(relative, attributes.size()));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            files.sort(Comparator.comparing((SkillFileEntry file) -> !file.path().equals(ENTRYPOINT))
                .thenComparing(SkillFileEntry::path));
            return files;
        } catch (NoSuchFileException error) {
            throw fileNotFound();
        } catch (IOException error) {
            throw new UncheckedIOException("读取 Skill 文件列表失败", error);
        }
    }

    String document(SkillEntity skill) {
        return document(requireSkillDirectory(skill.getProjectId(), skill.getDirectoryName()));
    }

    String document(Path directory) {
        String content = read(directory, ENTRYPOINT).content();
        if (content == null) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_SKILL_DOCUMENT",
                "SKILL.md 必须为不超过 256 KiB 的 UTF-8 文本");
        }
        return content;
    }

    SkillFileContentResponse read(SkillEntity skill, String relative) {
        return read(requireSkillDirectory(skill.getProjectId(), skill.getDirectoryName()), relative);
    }

    private SkillFileContentResponse read(Path directory, String relative) {
        String[] parts = relative.split("/", -1);
        for (String part : parts) {
            if (!SkillDirectoryNames.isSafeSegment(part)) {
                throw invalidPath();
            }
        }
        try {
            Path current = directory;
            for (int i = 0; i < parts.length - 1; i++) {
                Path parent = current.resolve(parts[i]);
                current = requireDirectory(parent, parent);
            }
            Path path = current.resolve(parts[parts.length - 1]);
            var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || !path.toRealPath().equals(path)) {
                throw invalidPath();
            }
            long size = attributes.size();
            String content = null;
            if (size <= SkillDocument.MAX_BYTES) {
                try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                    byte[] bytes = input.readNBytes(SkillDocument.MAX_BYTES + 1);
                    size = bytes.length > SkillDocument.MAX_BYTES ? Files.size(path) : bytes.length;
                    content = text(bytes);
                }
            }
            return new SkillFileContentResponse(relative, size, content == null, content);
        } catch (NoSuchFileException error) {
            throw fileNotFound();
        } catch (IOException error) {
            throw new UncheckedIOException("读取 Skill 文件失败", error);
        }
    }

    private String text(byte[] bytes) {
        if (bytes.length > SkillDocument.MAX_BYTES) {
            return null;
        }
        try {
            String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return content.chars().anyMatch(c -> Character.isISOControl(c)
                && c != '\n' && c != '\r' && c != '\t' && c != '\f') ? null : content;
        } catch (CharacterCodingException error) {
            return null;
        }
    }

    Removal stageRemoval(SkillEntity skill) throws IOException {
        Path directory;
        try {
            directory = directory(skill.getProjectId(), skill.getDirectoryName());
        } catch (NoSuchFileException missing) {
            return null;
        }
        Path staging = Files.createTempDirectory(directory.getParent().getParent(), ".skill-delete-");
        Path staged = staging.resolve(directory.getFileName());
        try {
            Files.move(directory, staged, ATOMIC_MOVE);
        } catch (IOException error) {
            cleanUpAfterFailure(staging, error);
            throw error;
        }
        return new Removal(directory, staged);
    }

    Path requireSkillDirectory(Long projectId, String name) {
        try {
            return directory(projectId, name);
        } catch (NoSuchFileException error) {
            throw fileNotFound();
        } catch (IOException error) {
            throw new UncheckedIOException("读取 Skill 目录失败", error);
        }
    }

    private Path directory(Long projectId, String name) throws IOException {
        if (name == null || !SkillDirectoryNames.isSafeSegment(name)) {
            throw invalidPath();
        }
        Path project = directories.projectRootPath(projectId);
        Path projectReal = requireDirectory(project, project.getParent().toRealPath().resolve(project.getFileName()));
        Path root = directories.skillsRootPath(projectId);
        Path rootReal = requireDirectory(root, projectReal.resolve(root.getFileName()));
        return requireDirectory(directories.skillDirectory(projectId, name), rootReal.resolve(name));
    }

    private Path requireDirectory(Path path, Path expected) throws IOException {
        if (!Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS).isDirectory()) {
            throw invalidPath();
        }
        Path real = path.toRealPath();
        if (!real.equals(expected)) {
            throw invalidPath();
        }
        return real;
    }

    static void cleanUpAfterFailure(Path directory, Throwable error) {
        try {
            deleteTree(directory);
        } catch (IOException cleanup) {
            error.addSuppressed(cleanup);
        }
    }

    private static void deleteTree(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes)
                throws IOException {
                if (!path.toRealPath().equals(path)) {
                    Files.delete(path);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path path, IOException error) throws IOException {
                if (error != null) {
                    throw error;
                }
                Files.delete(path);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    record Removal(Path original, Path staged) {
        void restoreAfterFailure(Throwable error) {
            try {
                Files.move(staged, original, ATOMIC_MOVE);
                Files.delete(staged.getParent());
            } catch (IOException cleanup) {
                error.addSuppressed(cleanup);
            }
        }

        void finish() throws IOException {
            deleteTree(staged.getParent());
        }
    }

    private static ApiException invalidPath() {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_SKILL_PATH", "Skill 文件路径不合法");
    }

    private static ApiException fileNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "SKILL_FILE_NOT_FOUND", "Skill 文件不存在");
    }
}
