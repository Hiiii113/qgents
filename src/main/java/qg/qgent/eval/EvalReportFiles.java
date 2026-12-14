package qg.qgent.eval;

import qg.qgent.eval.EvalReport.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** 评测报告的文件读写。 */
public final class EvalReportFiles {
    private EvalReportFiles() {}

    public static void writeAll(
        Path batchDir,
        SuiteReport suite,
        List<AttemptReport> attempts,
        SuiteReport baseline,
        ObjectMapper mapper)
        throws IOException {
        ObjectMapper pretty = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        Files.createDirectories(batchDir);
        for (AttemptReport attempt : attempts) {
            Path caseDir = batchDir.resolve(attempt.caseId());
            Files.createDirectories(caseDir);
            pretty.writeValue(caseDir.resolve("attempt-" + attempt.attempt() + ".json").toFile(), attempt);
        }
        pretty.writeValue(batchDir.resolve("suite.json").toFile(), suite);
        Files.writeString(batchDir.resolve("report.md"), EvalReportRenderer.renderMarkdown(suite, baseline));
    }

    public static SuiteReport readSuite(Path path, ObjectMapper mapper) throws IOException {
        Path file = Files.isDirectory(path) ? path.resolve("suite.json") : path;
        return mapper.readValue(file.toFile(), SuiteReport.class);
    }

    public static List<AttemptReport> readAttemptsFromDir(Path batchDir, ObjectMapper mapper)
        throws IOException {
        Path root = Files.isDirectory(batchDir) ? batchDir : batchDir.getParent();
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        List<AttemptReport> list = new ArrayList<>();
        try (var stream = Files.walk(root, 2)) {
            List<Path> files =
                stream
                    .filter(Files::isRegularFile)
                    .filter(
                        p -> {
                            String name = p.getFileName().toString();
                            return name.startsWith("attempt-") && name.endsWith(".json");
                        })
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            for (Path file : files) {
                list.add(mapper.readValue(file.toFile(), AttemptReport.class));
            }
        }
        return list;
    }

}
