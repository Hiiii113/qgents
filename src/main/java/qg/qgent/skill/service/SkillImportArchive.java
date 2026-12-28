package qg.qgent.skill.service;

import org.apache.commons.compress.archivers.zip.AsiExtraField;
import org.apache.commons.compress.archivers.zip.UnixStat;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel;
import org.springframework.http.HttpStatus;
import org.springframework.web.multipart.MultipartFile;
import qg.qgent.common.web.ApiException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

final class SkillImportArchive {
    static final String ENTRYPOINT = "SKILL.md";
    private static final int MAX_ZIP_BYTES = 6 * 1024 * 1024;
    private static final int MAX_EXPANDED_BYTES = 5 * 1024 * 1024;
    private static final int MAX_FILES = 100;

    record Package(String sourcePath, Map<String, byte[]> files) {
        SkillDocument document() {
            return SkillDocument.fromBytes(files.get(ENTRYPOINT));
        }
    }

    static List<Package> read(MultipartFile upload) {
        String name = upload.getOriginalFilename();
        try (var input = upload.getInputStream()) {
            if (ENTRYPOINT.equals(name)) {
                return List.of(new Package(".", Map.of(
                    ENTRYPOINT, input.readNBytes(SkillDocument.MAX_BYTES + 1))));
            }
            if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                throw invalid("请上传 SKILL.md 或 .zip 文件");
            }
            byte[] bytes = input.readNBytes(MAX_ZIP_BYTES + 1);
            if (bytes.length > MAX_ZIP_BYTES) {
                throw invalid("ZIP 文件超过 6 MiB");
            }
            return discover(readZip(bytes));
        } catch (IOException e) {
            throw invalid("无法读取上传文件或 ZIP 已损坏");
        }
    }

    private static Map<String, byte[]> readZip(byte[] bytes) throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        Map<String, String> paths = new HashMap<>();
        int remainingBytes = MAX_EXPANDED_BYTES;
        int fileCount = 0;
        try (var zip = ZipFile.builder().setSeekableByteChannel(new SeekableInMemoryByteChannel(bytes)).get()) {
            var entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                String path = checkedPath(entry);
                if (!entry.isDirectory() && ++fileCount > MAX_FILES) {
                    throw invalid("ZIP 文件数超过 100");
                }
                if (entry.getSize() > remainingBytes) {
                    throw invalid("ZIP 解压总大小超过 5 MiB");
                }
                byte[] contents;
                try (var input = zip.getInputStream(entry)) {
                    contents = input.readNBytes(remainingBytes + 1);
                }
                if (contents.length > remainingBytes) {
                    throw invalid("ZIP 解压总大小超过 5 MiB");
                }
                var crc = new CRC32();
                crc.update(contents);
                if (contents.length != entry.getSize() || crc.getValue() != entry.getCrc()) {
                    throw invalid("ZIP 条目损坏");
                }
                remainingBytes -= contents.length;
                if (!entry.isDirectory() && !junk(path)) {
                    registerPath(paths, path);
                    files.put(path, contents);
                }
            }
        }
        return files;
    }

    private static String checkedPath(ZipArchiveEntry entry) {
        int type = entry.getUnixMode() & UnixStat.FILE_TYPE_FLAG;
        if (entry.isUnixSymlink() || Arrays.stream(entry.getExtraFields())
            .anyMatch(field -> field instanceof AsiExtraField asi && asi.isLink())
            || type != 0 && type != UnixStat.FILE_FLAG && type != UnixStat.DIR_FLAG) {
            throw invalid("ZIP 仅允许普通文件和目录");
        }
        String name = entry.getName();
        if (new String(entry.getRawName(), StandardCharsets.ISO_8859_1).contains("\\")
            || name.contains("\\")) {
            throw invalid("ZIP 包含非法路径");
        }
        String path = entry.isDirectory() ? name.substring(0, name.length() - 1) : name;
        if (path.length() > 4096) {
            throw invalid("ZIP 条目路径过长");
        }
        for (String part : path.split("/", -1)) {
            if (!SkillDirectoryNames.isSafeSegment(part)) {
                throw invalid("ZIP 包含非法路径");
            }
        }
        return path;
    }

    private static boolean junk(String path) {
        return Arrays.stream(path.split("/"))
            .anyMatch(part -> part.equals("__MACOSX") || part.equals(".DS_Store"));
    }

    private static void registerPath(Map<String, String> paths, String path) {
        String key = path.toLowerCase(Locale.ROOT);
        if (paths.putIfAbsent(key, path) != null) {
            throw invalid("ZIP 包含重复或冲突的路径");
        }
        for (String parent = parent(path); !parent.isEmpty(); parent = parent(parent)) {
            String marker = parent + "/";
            String previous = paths.putIfAbsent(parent.toLowerCase(Locale.ROOT), marker);
            if (marker.equals(previous)) {
                break;
            }
            if (previous != null) {
                throw invalid("ZIP 包含重复或冲突的路径");
            }
        }
    }

    private static List<Package> discover(Map<String, byte[]> files) {
        Map<String, Map<String, byte[]>> roots = new TreeMap<>();
        for (String file : files.keySet()) {
            if (file.equals(ENTRYPOINT) || file.endsWith("/" + ENTRYPOINT)) {
                roots.put(parent(file), new TreeMap<>());
            }
        }
        if (roots.isEmpty()) {
            throw invalid("ZIP 中没有 SKILL.md");
        }
        files.forEach((file, contents) -> {
            String owner = null;
            for (String folder = parent(file); ; folder = parent(folder)) {
                if (roots.containsKey(folder)) {
                    owner = folder;
                }
                if (folder.isEmpty()) {
                    break;
                }
            }
            if (owner != null) {
                String relative = owner.isEmpty() ? file : file.substring(owner.length() + 1);
                roots.get(owner).put(relative, contents);
            }
        });
        return roots.entrySet().stream().filter(root -> !root.getValue().isEmpty())
            .map(root -> new Package(root.getKey().isEmpty() ? "." : root.getKey(), root.getValue()))
            .toList();
    }

    private static String parent(String path) {
        int slash = path.lastIndexOf('/');
        return slash == -1 ? "" : path.substring(0, slash);
    }

    private static ApiException invalid(String message) {
        return new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_SKILL_ARCHIVE", message);
    }
}
