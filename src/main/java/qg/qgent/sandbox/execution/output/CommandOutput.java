package qg.qgent.sandbox.execution.output;

import qg.qgent.sandbox.runtime.CommandExecutionResult;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * 统一命令输出的流式保存、有界脱敏保存和读取窗口；输出位于工作区旁侧目录。
 */
public final class CommandOutput {
    public static final int MAX_TAIL_LINES = 2000;
    public static final int MAX_TAIL_BYTES = 50 * 1024;
    private static final int TAR_BLOCK_SIZE = 512;
    private static final long MAX_USTAR_FILE_SIZE = 077777777777L;
    private static final int MAX_USTAR_ID = 07777777;
    private static final byte[] STDOUT_HEADER = "=== stdout ===\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] STDERR_HEADER = "=== stderr ===\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NEWLINE_STDERR_HEADER = "\n=== stderr ===\n".getBytes(StandardCharsets.UTF_8);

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
        byte[] nameBytes = entryName.getBytes(StandardCharsets.US_ASCII);
        if (nameBytes.length == 0 || nameBytes.length > 100) {
            throw new IllegalArgumentException("Invalid tar entry name: " + entryName);
        }
        Path stdoutFile = directory.resolve("stdout");
        Path stderrFile = directory.resolve("stderr");
        long stdoutSize = Files.exists(stdoutFile) ? Files.size(stdoutFile) : 0L;
        long stderrSize = Files.exists(stderrFile) ? Files.size(stderrFile) : 0L;
        boolean hasStdout = stdoutSize > 0;
        boolean hasStderr = stderrSize > 0;

        List<StreamPart> parts = new ArrayList<>();
        long payloadSize = 0L;
        if (hasStdout && hasStderr) {
            parts.add(StreamPart.ofBytes(STDOUT_HEADER));
            payloadSize += STDOUT_HEADER.length;
            parts.add(StreamPart.ofFile(stdoutFile));
            payloadSize += stdoutSize;
            byte[] stderrHeader = endsWithNewline(stdoutFile, stdoutSize) ? STDERR_HEADER : NEWLINE_STDERR_HEADER;
            parts.add(StreamPart.ofBytes(stderrHeader));
            payloadSize += stderrHeader.length;
            parts.add(StreamPart.ofFile(stderrFile));
            payloadSize += stderrSize;
        } else if (hasStdout) {
            parts.add(StreamPart.ofFile(stdoutFile));
            payloadSize += stdoutSize;
        } else if (hasStderr) {
            parts.add(StreamPart.ofFile(stderrFile));
            payloadSize += stderrSize;
        }
        if (payloadSize > MAX_USTAR_FILE_SIZE) {
            throw new IOException("Full log exceeds ustar file size limit: " + payloadSize);
        }

        byte[] header = buildUstarHeader(nameBytes, payloadSize, uid, gid);
        int padding = (int) ((TAR_BLOCK_SIZE - (payloadSize % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE);
        byte[] trailer = new byte[padding + TAR_BLOCK_SIZE * 2];

        List<StreamPart> archiveParts = new ArrayList<>(parts.size() + 2);
        archiveParts.add(StreamPart.ofBytes(header));
        archiveParts.addAll(parts);
        archiveParts.add(StreamPart.ofBytes(trailer));
        return new ChainedPartInputStream(archiveParts);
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

    private static boolean endsWithNewline(Path file, long size) throws IOException {
        if (size <= 0) return false;
        try (FileChannel channel = FileChannel.open(file)) {
            ByteBuffer last = ByteBuffer.allocate(1);
            channel.position(size - 1);
            return channel.read(last) == 1 && last.get(0) == '\n';
        }
    }

    private static byte[] buildUstarHeader(byte[] nameBytes, long size, int uid, int gid) {
        byte[] header = new byte[TAR_BLOCK_SIZE];
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
        writeOctal(header, 100, 8, 0644L);
        writeOctal(header, 108, 8, uid >= 0 && uid <= MAX_USTAR_ID ? uid : 0L);
        writeOctal(header, 116, 8, gid >= 0 && gid <= MAX_USTAR_ID ? gid : 0L);
        writeOctal(header, 124, 12, size);
        writeOctal(header, 136, 12, Math.max(0L, Instant.now().getEpochSecond()));
        Arrays.fill(header, 148, 156, (byte) ' ');
        header[156] = '0';
        byte[] magic = "ustar\0".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, header, 257, magic.length);
        header[263] = '0';
        header[264] = '0';
        long checksum = 0L;
        for (byte value : header) {
            checksum += value & 0xff;
        }
        String sum = String.format("%06o", checksum);
        System.arraycopy(sum.getBytes(StandardCharsets.US_ASCII), 0, header, 148, 6);
        header[154] = 0;
        header[155] = ' ';
        return header;
    }

    private static void writeOctal(byte[] target, int offset, int length, long value) {
        String formatted = String.format("%0" + (length - 1) + "o", value);
        byte[] bytes = formatted.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, target, offset, bytes.length);
        target[offset + length - 1] = 0;
    }

    private interface StreamPart {
        InputStream open() throws IOException;

        static StreamPart ofBytes(byte[] bytes) {
            return () -> new ByteArrayInputStream(bytes);
        }

        static StreamPart ofFile(Path path) {
            return () -> Files.newInputStream(path);
        }
    }

    /** Opens each part lazily and guarantees active stream closure even if aborted mid-transfer. */
    private static final class ChainedPartInputStream extends InputStream {
        private final List<StreamPart> parts;
        private int index;
        private InputStream current;
        private boolean closed;

        ChainedPartInputStream(List<StreamPart> parts) {
            this.parts = parts;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int count = read(single, 0, 1);
            return count == -1 ? -1 : single[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (closed) return -1;
            if (length == 0) return 0;
            while (true) {
                if (current == null) {
                    if (index >= parts.size()) return -1;
                    current = parts.get(index++).open();
                }
                int read = current.read(buffer, offset, length);
                if (read != -1) return read;
                current.close();
                current = null;
            }
        }

        @Override
        public void close() throws IOException {
            closed = true;
            if (current != null) {
                try {
                    current.close();
                } finally {
                    current = null;
                }
            }
        }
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
