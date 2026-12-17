package qg.qgent.sandbox.execution.handler;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import qg.qgent.harness.tool.ToolOutput;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 在后端进程内查找工作区文件并检索 UTF-8 文本，不启动容器也不创建不存在的目录。
 */
@Component
@RequiredArgsConstructor
public class FileSearchTool {
    public static final int DEFAULT_LIMIT = 200;
    public static final int MAX_LIMIT = 1000;
    public static final int MAX_MATCHES = 200;
    public static final int MAX_OUTPUT_BYTES = 50 * 1024;
    public static final int MAX_CONTEXT_LINES = 5;

    private static final Set<String> IGNORED_DIRECTORIES =
        Set.of(
            ".git",
            ".svn",
            ".hg",
            "node_modules",
            "target",
            "build",
            "dist",
            ".gradle",
            ".qgents-output");
    private static final int BINARY_SAMPLE_BYTES = 8192;

    private final RepositoryFileResolver files;

    public enum GrepMode {
        CONTENT,
        FILES
    }

    public ToolOutput find(Path workspace, String path, String glob, int limit) {
        Path root = files.resolveExistingIfPresent(workspace, ".").orElse(null);
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return ToolOutput.ok("No files found.");
        }
        Path target = files.resolveExistingIfPresent(root, path).orElse(null);
        if (target == null || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            return ToolOutput.ok("No files found.");
        }
        GlobFilter filter = new GlobFilter(glob);
        List<String> matches = new ArrayList<>();
        try {
            Files.walkFileTree(
                target,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(
                        Path dir, BasicFileAttributes attributes) {
                        checkInterrupted();
                        if (attributes.isSymbolicLink()) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!dir.equals(target) && ignoredDirectory(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(
                        Path file, BasicFileAttributes attributes) {
                        checkInterrupted();
                        if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                            return FileVisitResult.CONTINUE;
                        }
                        if (filter.matches(root.relativize(file), target.relativize(file))) {
                            matches.add(relative(root, file));
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
        } catch (IOException exception) {
            throw new IllegalStateException(
                "File discovery failed: " + exception.getMessage(), exception);
        }
        matches.sort(Comparator.naturalOrder());
        boolean truncated = matches.size() > limit;
        List<String> selected = matches.subList(0, Math.min(limit, matches.size()));
        if (selected.isEmpty()) {
            return ToolOutput.ok("No files found.");
        }
        StringBuilder out = new StringBuilder(String.join("\n", selected));
        if (truncated) {
            out.append("\n\n[Results truncated at ")
                .append(limit)
                .append(limit == 1 ? " file" : " files")
                .append(". Narrow path or glob to see more.]");
        }
        return ToolOutput.ok(out.toString());
    }

    public ToolOutput grep(
        Path workspace,
        String pattern,
        boolean fixedStrings,
        String path,
        String glob,
        boolean ignoreCase,
        GrepMode mode,
        int contextLines) {
        Path root = files.resolveExistingIfPresent(workspace, ".").orElse(null);
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            return ToolOutput.ok("No matches found.");
        }
        Path target = files.resolveExistingIfPresent(root, path).orElse(null);
        if (target == null) {
            return ToolOutput.ok("No matches found.");
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
            && !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
            return ToolOutput.ok("No matches found.");
        }
        int flags = ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
        Pattern matcher =
            Pattern.compile(fixedStrings ? Pattern.quote(pattern) : pattern, flags);
        GlobFilter fileFilter = glob == null || glob.isBlank() ? null : new GlobFilter(glob);
        List<Path> candidates;
        try {
            candidates = candidateFiles(root, target, fileFilter);
        } catch (IOException exception) {
            throw new IllegalStateException(
                "Code search failed: " + exception.getMessage(), exception);
        }
        Output output = new Output();
        int matchCount = 0;
        boolean truncatedByMatches = false;
        for (Path file : candidates) {
            checkInterrupted();
            List<String> lines;
            try {
                if (!looksText(file)) continue;
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (MalformedInputException exception) {
                continue;
            } catch (IOException exception) {
                throw new IllegalStateException(
                    "Code search failed: " + exception.getMessage(), exception);
            }
            List<Integer> matches = new ArrayList<>();
            for (int index = 0; index < lines.size(); index++) {
                if (matcher.matcher(lines.get(index)).find()) {
                    matches.add(index);
                }
            }
            if (matches.isEmpty()) continue;
            String relativePath = relative(root, file);
            if (mode == GrepMode.FILES) {
                if (!output.append(relativePath)) {
                    break;
                }
                matchCount++;
                if (matchCount >= MAX_MATCHES) {
                    truncatedByMatches = true;
                    break;
                }
                continue;
            }

            int remaining = MAX_MATCHES - matchCount;
            int take = Math.min(remaining, matches.size());
            List<Integer> included = matches.subList(0, take);
            int nextExcludedMatch =
                matches.size() > take ? matches.get(take) : Integer.MAX_VALUE;
            Set<Integer> matchedLines = new HashSet<>(included);
            int lastEmitted = -1;
            int emittedMatches = 0;
            boolean outputFull = false;
            for (int position = 0; position < included.size(); position++) {
                int matchLine = included.get(position);
                int start = Math.max(0, matchLine - contextLines);
                int end = Math.min(lines.size() - 1, matchLine + contextLines);
                if (position == included.size() - 1 && nextExcludedMatch != Integer.MAX_VALUE) {
                    end = Math.min(end, nextExcludedMatch - 1);
                }
                for (int line = start; line <= end; line++) {
                    if (line <= lastEmitted) continue;
                    String separator = matchedLines.contains(line) ? ":" : "-";
                    String rendered =
                        relativePath
                            + separator
                            + (line + 1)
                            + separator
                            + lines.get(line);
                    if (!output.append(rendered)) {
                        outputFull = true;
                        break;
                    }
                    lastEmitted = line;
                    if (matchedLines.contains(line)) emittedMatches++;
                }
                if (outputFull) break;
            }
            matchCount += emittedMatches;
            boolean reachedMatchLimit = matchCount >= MAX_MATCHES;
            truncatedByMatches |= reachedMatchLimit;
            if (outputFull || reachedMatchLimit) break;
        }
        if (output.isEmpty() && !output.truncatedByBytes) {
            return ToolOutput.ok("No matches found.");
        }
        StringBuilder result = new StringBuilder(output.text());
        if (output.truncatedByBytes || truncatedByMatches) {
            result.append("\n\n").append(truncationNotice(mode, truncatedByMatches, output.truncatedByBytes));
        }
        return ToolOutput.ok(result.toString());
    }

    private List<Path> candidateFiles(
        Path workspace, Path target, GlobFilter filter) throws IOException {
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return filter == null
                    || filter.matches(
                        workspace.relativize(target),
                        target.getFileName())
                ? List.of(target)
                : List.of();
        }
        List<Path> candidates = new ArrayList<>();
        Files.walkFileTree(
            target,
            new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(
                    Path dir, BasicFileAttributes attributes) {
                    checkInterrupted();
                    if (attributes.isSymbolicLink()) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (!dir.equals(target) && ignoredDirectory(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(
                    Path file, BasicFileAttributes attributes) {
                    checkInterrupted();
                    if (attributes.isSymbolicLink() || !attributes.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (filter == null
                        || filter.matches(
                            workspace.relativize(file),
                            target.relativize(file),
                            file.getFileName())) {
                        candidates.add(file);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        candidates.sort(
            Comparator.comparing(path -> relative(workspace, path)));
        return candidates;
    }

    private boolean looksText(Path file) throws IOException {
        byte[] sample = new byte[BINARY_SAMPLE_BYTES];
        try (InputStream input = Files.newInputStream(file)) {
            int read = input.read(sample);
            for (int index = 0; index < read; index++) {
                if (sample[index] == 0) return false;
            }
        }
        return true;
    }

    private static boolean ignoredDirectory(Path directory) {
        Path name = directory.getFileName();
        return name != null && IGNORED_DIRECTORIES.contains(name.toString());
    }

    private static String relative(Path workspace, Path file) {
        return workspace.relativize(file).toString().replace('\\', '/');
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Search interrupted");
        }
    }

    private static String truncationNotice(
        GrepMode mode, boolean byMatches, boolean byBytes) {
        if (byBytes && byMatches) {
            return "[Results truncated at 200 matches and 50 KiB. Narrow pattern, path, or glob to see more.]";
        }
        if (byBytes) {
            return "[Output truncated at 50 KiB. Narrow pattern, path, or glob to see more.]";
        }
        if (mode == GrepMode.FILES) {
            return "[Results truncated at 200 files. Narrow path or glob to see more.]";
        }
        return "[Results truncated at 200 matches. Narrow pattern, path, or glob to see more.]";
    }

    private static final class GlobFilter {
        private final PathMatcher matcher;
        private final PathMatcher strippedMatcher;

        private GlobFilter(String glob) {
            try {
                this.matcher =
                    Path.of(".").getFileSystem().getPathMatcher("glob:" + glob);
                this.strippedMatcher =
                    glob.startsWith("**/")
                        ? Path.of(".").getFileSystem().getPathMatcher("glob:" + glob.substring(3))
                        : null;
            } catch (RuntimeException exception) {
                throw new IllegalArgumentException("Invalid glob pattern: " + glob);
            }
        }

        private boolean matches(Path... candidates) {
            for (Path candidate : candidates) {
                if (candidate == null) continue;
                try {
                    if (matcher.matches(candidate)) return true;
                    if (strippedMatcher != null && strippedMatcher.matches(candidate)) return true;
                } catch (RuntimeException ignored) {
                    // 不同根产生的路径分隔符形式不匹配时尝试下一个候选。
                }
            }
            return false;
        }
    }

    private static final class Output {
        private final StringBuilder text = new StringBuilder();
        private int bytes;
        private boolean truncatedByBytes;

        private boolean append(String line) {
            byte[] encoded = line.getBytes(StandardCharsets.UTF_8);
            int separator = text.isEmpty() ? 0 : 1;
            if (bytes + separator + encoded.length <= MAX_OUTPUT_BYTES) {
                if (separator == 1) text.append('\n');
                text.append(line);
                bytes += separator + encoded.length;
                return true;
            }
            if (text.isEmpty()) {
                int end = MAX_OUTPUT_BYTES;
                while (end > 0 && (encoded[end] & 0xC0) == 0x80) {
                    end--;
                }
                if (end > 0) {
                    text.append(new String(encoded, 0, end, StandardCharsets.UTF_8));
                    bytes = end;
                }
            }
            truncatedByBytes = true;
            return false;
        }

        private boolean isEmpty() {
            return text.isEmpty();
        }

        private String text() {
            return text.toString();
        }
    }
}
