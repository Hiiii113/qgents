package qg.qgent.github.tool;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class GitHubFormatSupport {
    static final List<String> LONG_TEXT_KEYS = List.of("body", "content", "patch", "diff");
    static final Set<String> LONG_TEXT_KEY_SET = Set.copyOf(LONG_TEXT_KEYS);

    private static final String CLIPPED = "… [truncated]";
    private static final Set<String> NOISE_KEYS = Set.of(
        "node_id", "gravatar_id", "site_admin", "user_view_type", "_links", "performed_via_github_app");

    private GitHubFormatSupport() {
    }

    static Map<String, JsonNode> meaningfulFields(JsonNode object) {
        Map<String, JsonNode> result = new LinkedHashMap<>();
        boolean hasHtmlUrl = object.hasNonNull("html_url") && !object.get("html_url").asText().isBlank();
        Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            String key = entry.getKey();
            JsonNode val = entry.getValue();
            if (val == null || val.isNull()) continue;
            if (isNoiseKey(key, hasHtmlUrl)) continue;
            result.put(key, val);
        }
        return result;
    }

    private static boolean isNoiseKey(String key, boolean hasHtmlUrl) {
        if (NOISE_KEYS.contains(key)) return true;
        if ("url".equals(key) && hasHtmlUrl) return true;
        return key.endsWith("_url") && !"html_url".equals(key);
    }

    static String compactScalarFields(Map<String, JsonNode> fields, int limit) {
        List<String> pairs = new ArrayList<>();
        for (var entry : fields.entrySet()) {
            if (!entry.getValue().isValueNode()) continue;
            pairs.add(entry.getKey() + "=" + singleLine(scalarText(entry.getValue()), 60));
            if (pairs.size() >= limit) break;
        }
        return String.join(", ", pairs);
    }

    static String textField(Map<String, JsonNode> fields, String key) {
        JsonNode node = fields.get(key);
        if (node == null || !node.isTextual()) return null;
        String value = node.asText();
        return value.isBlank() ? null : value;
    }

    static String scalarText(JsonNode node) {
        return node.isTextual() ? node.asText() : node.toString();
    }

    static String shortSha(String sha) {
        if (sha.length() >= 12 && sha.matches("[0-9a-fA-F]+")) {
            return sha.substring(0, 7);
        }
        return sha;
    }

    static String singleLine(String text, int maxChars) {
        String firstLine = text.replace("\r\n", "\n").replace('\r', '\n');
        int nl = firstLine.indexOf('\n');
        if (nl >= 0) firstLine = firstLine.substring(0, nl);
        String compact = firstLine.strip().replaceAll("\\s+", " ");
        if (compact.length() <= maxChars) return compact;
        return clip(compact, maxChars);
    }

    static Rendered boundLine(String line, int budget) {
        if (line.length() <= budget) return new Rendered(line, false);
        return new Rendered(clip(line, budget), true);
    }

    static String clip(String text, int budget) {
        if (budget <= 0) return "";
        if (text.length() <= budget) return text;
        if (budget <= CLIPPED.length()) return text.substring(0, safeCut(text, budget));
        int cut = safeCut(text, budget - CLIPPED.length());
        return text.substring(0, cut) + CLIPPED;
    }

    private static int safeCut(String text, int limit) {
        int cut = Math.min(limit, text.length());
        if (cut > 0 && Character.isHighSurrogate(text.charAt(cut - 1))) {
            cut--;
        }
        return cut;
    }

    record Rendered(String text, boolean truncated) {
    }
}
