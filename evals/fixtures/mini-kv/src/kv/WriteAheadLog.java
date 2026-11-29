package kv;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * 追加写预写日志。帧格式为：4 字节 payload 长度、4 字节 CRC32、payload。
 *
 * <p>payload 由 {@link Entry#writeTo(DataOutputStream)} 编码。
 */
public final class WriteAheadLog implements Closeable {
    private static final int HEADER_BYTES = 8;

    private final Path file;
    private OutputStream out;

    public WriteAheadLog(Path file) throws IOException {
        this.file = file;
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
    }

    public Path path() {
        return file;
    }

    /**
     * 按顺序回放所有记录。
     */
    public synchronized List<Entry> replay() throws IOException {
        List<Entry> entries = new ArrayList<>();
        if (!Files.exists(file)) {
            return entries;
        }
        byte[] data = Files.readAllBytes(file);
        int position = 0;
        while (position < data.length) {
            ByteBuffer frame = ByteBuffer.wrap(data, position, data.length - position);
            int length = frame.getInt();
            frame.getInt();
            byte[] payload = new byte[length];
            frame.get(payload);
            entries.add(decode(payload));
            position += HEADER_BYTES + length;
        }
        return entries;
    }

    public synchronized void append(Entry entry) throws IOException {
        if (out == null) {
            out = new BufferedOutputStream(
                Files.newOutputStream(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND));
        }
        byte[] payload = encode(entry);
        CRC32 crc = new CRC32();
        crc.update(payload, 0, payload.length);
        ByteBuffer frame = ByteBuffer.allocate(HEADER_BYTES + payload.length);
        frame.putInt(payload.length);
        frame.putInt((int) crc.getValue());
        frame.put(payload);
        out.write(frame.array());
        out.flush();
    }

    /**
     * 清空日志，用于压缩完成后回收旧记录。
     */
    public synchronized void reset() throws IOException {
        if (out != null) {
            out.close();
            out = null;
        }
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[0], StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    @Override
    public synchronized void close() throws IOException {
        if (out != null) {
            out.close();
            out = null;
        }
    }

    private static byte[] encode(Entry entry) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream data = new DataOutputStream(bytes)) {
            entry.writeTo(data);
        }
        return bytes.toByteArray();
    }

    private static Entry decode(byte[] payload) throws IOException {
        try (DataInputStream data = new DataInputStream(new ByteArrayInputStream(payload))) {
            return Entry.readFrom(data);
        }
    }
}
