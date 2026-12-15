package qg.qgent.sandbox.execution.output;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 将宿主机命令输出目录流式打包为单文件 POSIX ustar tar 流，供写入容器 {@code /tmp}。
 */
final class CommandLogArchive {
    private static final int TAR_BLOCK_SIZE = 512;
    private static final long MAX_USTAR_FILE_SIZE = 077777777777L;
    private static final int MAX_USTAR_ID = 07777777;
    private static final byte[] STDOUT_HEADER = "=== stdout ===\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] STDERR_HEADER = "=== stderr ===\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] NEWLINE_STDERR_HEADER = "\n=== stderr ===\n".getBytes(StandardCharsets.UTF_8);

    private CommandLogArchive() {
    }

    static InputStream open(Path directory, String entryName, int uid, int gid) throws IOException {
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
}
