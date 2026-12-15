package qg.qgent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 计算用例版本指纹（SHA-256），覆盖影响可比性的指令、初始状态、固定仓库、隐藏测试与验收条件。
 */
public final class EvalCaseVersioner {

    private EvalCaseVersioner() {}

    public record CaseSnapshot(
        String caseId,
        String caseVersion,
        String suite,
        String description,
        int timeoutSeconds,
        int defaultRepeat,
        String fixtureDigest,
        String hiddenTestDigest,
        String checksJson,
        String definitionJson) {}

    public static CaseSnapshot snapshot(EvalCase evalCase, Path evalsDir, ObjectMapper json)
        throws IOException {
        ObjectMapper canonicalMapper =
            json.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

        EvalCase.InitialState state = evalCase.getInitialState();
        String fixtureDigest = null;
        String hiddenTestDigest = null;
        if (state != null && state.getCodingRepo() != null && evalsDir != null) {
            if (state.getCodingRepo().getFixtureDir() != null) {
                fixtureDigest = digestDirectory(evalsDir.resolve(state.getCodingRepo().getFixtureDir()));
            }
            if (state.getCodingRepo().getHiddenTestDir() != null) {
                hiddenTestDigest =
                    digestDirectory(evalsDir.resolve(state.getCodingRepo().getHiddenTestDir()));
            }
        }

        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("id", evalCase.getId());
        canonical.put("suite", evalCase.getSuite());
        canonical.put("turns", evalCase.effectiveTurns());
        canonical.put("initialState", resolvedInitialState(state, evalsDir));
        canonical.put("fixtureDigest", fixtureDigest);
        canonical.put("hiddenTestDigest", hiddenTestDigest);
        canonical.put("checks", evalCase.getChecks());

        String definitionJson = canonicalMapper.writeValueAsString(canonical);
        String checksJson = canonicalMapper.writeValueAsString(evalCase.getChecks());
        String caseVersion = sha256Hex(definitionJson.getBytes(StandardCharsets.UTF_8));

        return new CaseSnapshot(
            evalCase.getId(),
            caseVersion,
            evalCase.getSuite(),
            evalCase.getDescription(),
            evalCase.getTimeoutSeconds(),
            evalCase.getRepeat(),
            fixtureDigest,
            hiddenTestDigest,
            checksJson,
            definitionJson);
    }

    private static Map<String, Object> resolvedInitialState(
        EvalCase.InitialState state, Path evalsDir) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        if (state == null) {
            return out;
        }
        out.put("actorRole", state.getActorRole());
        out.put("projectMemory", resolveText(evalsDir, state.getProjectMemory()));
        out.put("topicMemory", resolveText(evalsDir, state.getTopicMemory()));
        out.put("agentMemory", resolveText(evalsDir, state.getAgentMemory()));
        out.put("topicHistory", state.getTopicHistory());
        List<Map<String, Object>> otherTopics = new ArrayList<>();
        if (state.getOtherTopics() != null) {
            for (EvalCase.OtherTopicSpec other : state.getOtherTopics()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", other.getName());
                item.put("requesterInTopic", other.isRequesterInTopic());
                item.put("agentInTopic", other.isAgentInTopic());
                item.put("topicMemory", resolveText(evalsDir, other.getTopicMemory()));
                item.put("history", other.getHistory());
                otherTopics.add(item);
            }
        }
        out.put("otherTopics", otherTopics);
        if (state.getSkills() != null && !state.getSkills().isEmpty()) {
            List<Map<String, Object>> skills = new ArrayList<>();
            for (EvalCase.SkillSpec skill : state.getSkills()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", skill.getName());
                item.put("description", skill.getDescription());
                item.put("content", resolveText(evalsDir, skill.getContent()));
                item.put("visibility", skill.getVisibility());
                skills.add(item);
            }
            out.put("skills", skills);
        }
        if (state.getExtraWorkspaces() != null && !state.getExtraWorkspaces().isEmpty()) {
            List<Map<String, Object>> extra = new ArrayList<>();
            for (EvalCase.ExtraWorkspaceSpec ws : state.getExtraWorkspaces()) {
                Map<String, Object> item = new LinkedHashMap<>();
                if (ws.getCodingRepo() != null) {
                    Map<String, Object> repo = new LinkedHashMap<>();
                    repo.put("fixtureDir", ws.getCodingRepo().getFixtureDir());
                    repo.put("targetDir", ws.getCodingRepo().getTargetDir());
                    if (evalsDir != null && ws.getCodingRepo().getFixtureDir() != null) {
                        repo.put(
                            "fixtureDigest",
                            digestDirectory(evalsDir.resolve(ws.getCodingRepo().getFixtureDir())));
                    }
                    item.put("codingRepo", repo);
                }
                extra.add(item);
            }
            out.put("extraWorkspaces", extra);
        }
        if (state.getCodingRepo() != null) {
            Map<String, Object> coding = new LinkedHashMap<>();
            coding.put("fixtureDir", state.getCodingRepo().getFixtureDir());
            coding.put("targetDir", state.getCodingRepo().getTargetDir());
            coding.put("hiddenTestDir", state.getCodingRepo().getHiddenTestDir());
            coding.put("verifyCommand", state.getCodingRepo().getVerifyCommand());
            out.put("codingRepo", coding);
        }
        return out;
    }

    static String resolveText(Path evalsDir, String value) throws IOException {
        if (value == null || value.isBlank()) {
            return value;
        }
        if (evalsDir == null || value.contains("\n") || value.contains("\r")) {
            return value;
        }
        try {
            Path candidate = evalsDir.resolve(value);
            if (Files.isRegularFile(candidate)) {
                return Files.readString(candidate, StandardCharsets.UTF_8);
            }
        } catch (InvalidPathException ignored) {
            // 内联文本
        }
        return value;
    }

    static String digestDirectory(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        MessageDigest md = sha256();
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> files =
                walk.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> dir.relativize(p).toString().replace('\\', '/')))
                    .toList();
            for (Path file : files) {
                String rel = dir.relativize(file).toString().replace('\\', '/');
                md.update(rel.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
                md.update(Files.readAllBytes(file));
                md.update((byte) 0);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    public static String sha256Hex(byte[] bytes) {
        MessageDigest md = sha256();
        md.update(bytes);
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
