package qg.qgent.sandbox.execution.output;

import qg.qgent.sandbox.runtime.CommandExecutionResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 统一命令输出的流式保存、有界脱敏保存和读取窗口；输出位于工作区旁侧目录。
 */
public final class CommandOutput {
    public static final int MAX_TAIL_LINES = 2000;
    public static final int MAX_TAIL_BYTES = 50 * 1024;

    public record CombinedTail(CommandTail stdout, CommandTail stderr) {
        public boolean truncated() {
            return stdout.truncated() || stderr.truncated();
        }
    }

    private CommandOutput() {
    }

    public static Path directory(Path workspace, Long id) {
        return workspace
            .getParent()
            .resolve(".qgents-output")
            .resolve(workspace.getFileName())
            .resolve(id.toString());
    }

    /**
     * 非流式执行结束后保存结果；带凭证的命令只保存有界、脱敏后的输出。
     */
    public static void save(
        Path directory, CommandExecutionResult result, Map<String, String> environment) {
        try {
            Files.createDirectories(directory);
            for (String stream : List.of("stdout", "stderr")) {
                String text =
                    String.join(
                        "\n",
                        "stdout".equals(stream)
                            ? result.getStandardOutput()
                            : result.getStandardError());
                Files.writeString(directory.resolve(stream), redact(text, environment));
            }
        } catch (IOException exception) {
            throw new IllegalStateException("保存命令输出失败", exception);
        }
    }

    public static CommandStreamWindow read(
        Path directory, String stream, long offset, int maxBytes) {
        Path file = directory.resolve(stream);
        if (!Files.exists(file))
            return new CommandStreamWindow("", offset, false);
        try (var input = java.nio.channels.FileChannel.open(file)) {
            long size = input.size();
            input.position(Math.min(offset, size));
            var buffer =
                java.nio.ByteBuffer.allocate(
                    (int) Math.min(maxBytes, Math.max(0, size - offset)));
            while (buffer.hasRemaining() && input.read(buffer) != -1) {
            }
            buffer.flip();
            var text = java.nio.CharBuffer.allocate(buffer.remaining());
            var decoder =
                StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE);
            decoder.decode(buffer, text, false);
            long next = offset + buffer.position();
            text.flip();
            return new CommandStreamWindow(text.toString(), next, next < size);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("读取命令输出失败", exception);
        }
    }

    public static CommandTail tail(Path directory, String stream) {
        return tail(directory, stream, MAX_TAIL_LINES, MAX_TAIL_BYTES);
    }

    public static CommandTail tail(Path directory, String stream, int maxLines, int maxBytes) {
        Path file = directory.resolve(stream);
        if (!Files.exists(file)) return new CommandTail("", false);
        try (var input = FileChannel.open(file)) {
            long size = input.size();
            if (size == 0) return new CommandTail("", false);
            if (maxLines <= 0 || maxBytes <= 0) return new CommandTail("", true);
            long offset = Math.max(0, size - maxBytes);
            input.position(offset);
            int readSize = (int) Math.min(size, maxBytes);
            byte[] bytes = new byte[readSize];
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining() && input.read(buffer) != -1) {
            }
            int len = buffer.position();
            int start = 0;
            if (offset > 0) {
                while (start < len && (bytes[start] & 0xc0) == 0x80) {
                    start++;
                }
            }
            int scanEnd = (len > start && bytes[len - 1] == '\n') ? len - 1 : len;
            int newlines = 0;
            int lineStart = start;
            boolean lineTruncated = false;
            for (int i = scanEnd - 1; i >= start; i--) {
                if (bytes[i] == '\n') {
                    newlines++;
                    if (newlines == maxLines) {
                        lineStart = i + 1;
                        lineTruncated = true;
                        break;
                    }
                }
            }
            String text =
                StandardCharsets.UTF_8
                    .decode(ByteBuffer.wrap(bytes, lineStart, len - lineStart))
                    .toString();
            // 非法字节解码为 U+FFFD 后可能占用更多 UTF-8 字节。
            if (text.indexOf('\uFFFD') >= 0) {
                byte[] decoded = text.getBytes(StandardCharsets.UTF_8);
                if (decoded.length > maxBytes) {
                    int first = decoded.length - maxBytes;
                    while ((decoded[first] & 0xc0) == 0x80) first++;
                    return new CommandTail(
                        new String(decoded, first, decoded.length - first, StandardCharsets.UTF_8), true);
                }
            }
            return new CommandTail(text, offset > 0 || lineTruncated);
        } catch (IOException exception) {
            throw new IllegalStateException("读取命令输出失败", exception);
        }
    }

    public static CombinedTail tail(Path directory) {
        return tail(directory, MAX_TAIL_LINES, MAX_TAIL_BYTES);
    }

    public static CombinedTail tail(Path directory, int maxLines, int maxBytes) {
        CommandTail rawOut = tail(directory, "stdout", maxLines, maxBytes);
        CommandTail rawErr = tail(directory, "stderr", maxLines, maxBytes);
        if (rawOut.text().isEmpty() || rawErr.text().isEmpty()) {
            return new CombinedTail(rawOut, rawErr);
        }
        int outLines = lineCount(rawOut.text());
        int errLines = lineCount(rawErr.text());
        int outBytes = byteCount(rawOut.text());
        int errBytes = byteCount(rawErr.text());
        if (outLines + errLines <= maxLines && outBytes + errBytes <= maxBytes) {
            return new CombinedTail(rawOut, rawErr);
        }
        int[] lineBudget = splitBudget(maxLines, outLines, errLines);
        int[] byteBudget = splitBudget(maxBytes, outBytes, errBytes);
        CommandTail stdout =
            (lineBudget[0] < outLines || byteBudget[0] < outBytes)
                ? tail(directory, "stdout", lineBudget[0], byteBudget[0])
                : rawOut;
        CommandTail stderr =
            (lineBudget[1] < errLines || byteBudget[1] < errBytes)
                ? tail(directory, "stderr", lineBudget[1], byteBudget[1])
                : rawErr;
        return new CombinedTail(stdout, stderr);
    }

    public static int lineCount(String text) {
        if (text == null || text.isEmpty()) return 0;
        int lines = 1;
        int end = text.endsWith("\n") ? text.length() - 1 : text.length();
        for (int i = 0; i < end; i++) {
            if (text.charAt(i) == '\n') lines++;
        }
        return lines;
    }

    public static int byteCount(String text) {
        return text == null || text.isEmpty() ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Streams host stdout/stderr files into a single-file POSIX ustar tar archive without loading
     * the full log into heap memory.
     */
    public static InputStream openFullLogTar(Path directory, String entryName, int uid, int gid)
        throws IOException {
        return CommandLogArchive.open(directory, entryName, uid, gid);
    }

    private static int[] splitBudget(int total, int firstNeed, int secondNeed) {
        if (firstNeed + secondNeed <= total) {
            return new int[] {firstNeed, secondNeed};
        }
        int half = total / 2;
        if (firstNeed <= half) {
            return new int[] {firstNeed, total - firstNeed};
        }
        if (secondNeed <= half) {
            return new int[] {total - secondNeed, secondNeed};
        }
        return new int[] {total - half, half};
    }

    public static String redact(String value, Map<String, String> environment) {
        String text = value == null ? "" : value;
        for (String secret : environment.values())
            if (secret != null && secret.length() >= 8) text = text.replace(secret, "[redacted]");
        return text;
    }

    /**
     * 限制内存摘要，同时按需将完整字节流保存到输出文件。
     */
    public static final class LimitedOutputStream extends OutputStream {
        private final int limit;
        private final ByteArrayOutputStream delegate;
        private boolean truncated;
        private final OutputStream fullOutput;

        public LimitedOutputStream(int limit, Path path) {
            this.limit = limit;
            try {
                if (path != null) Files.createDirectories(path.getParent());
                fullOutput =
                    path == null
                        ? OutputStream.nullOutputStream()
                        : Files.newOutputStream(path);
            } catch (IOException exception) {
                throw new IllegalStateException("无法创建输出文件", exception);
            }
            this.delegate = new ByteArrayOutputStream(Math.min(limit, 8192));
        }

        @Override
        public void write(int value) throws IOException {
            fullOutput.write(value);
            if (delegate.size() < limit) {
                delegate.write(value);
            } else {
                truncated = true;
            }
        }

        @Override
        public void write(byte[] values, int offset, int length) throws IOException {
            fullOutput.write(values, offset, length);
            fullOutput.flush();
            int writable = Math.min(length, Math.max(0, limit - delegate.size()));
            if (writable > 0) {
                delegate.write(values, offset, writable);
            }
            truncated |= writable < length;
        }

        @Override
        public void close() throws IOException {
            fullOutput.close();
        }

        public List<String> lines() {
            String value = value();
            if (truncated) value += System.lineSeparator() + "[output exceeded limit and was truncated]";
            return value.isEmpty() ? List.of() : Arrays.asList(value.split("\\R"));
        }

        String value() {
            return delegate.toString(StandardCharsets.UTF_8);
        }

        boolean isTruncated() {
            return truncated;
        }
    }
}
