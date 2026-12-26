package qg.qgent.github.tool;

import com.fasterxml.jackson.databind.JsonNode;
import qg.qgent.github.tool.GitHubFormatSupport.Rendered;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static qg.qgent.github.tool.GitHubFormatSupport.LONG_TEXT_KEYS;
import static qg.qgent.github.tool.GitHubFormatSupport.LONG_TEXT_KEY_SET;
import static qg.qgent.github.tool.GitHubFormatSupport.boundLine;
import static qg.qgent.github.tool.GitHubFormatSupport.clip;
import static qg.qgent.github.tool.GitHubFormatSupport.compactScalarFields;
import static qg.qgent.github.tool.GitHubFormatSupport.meaningfulFields;
import static qg.qgent.github.tool.GitHubFormatSupport.scalarText;
import static qg.qgent.github.tool.GitHubFormatSupport.shortSha;
import static qg.qgent.github.tool.GitHubFormatSupport.singleLine;
import static qg.qgent.github.tool.GitHubFormatSupport.textField;

final class GitHubObjectFormatter {
    private static final int MAX_INLINE_FIELDS = 4;
    private static final int MAX_DEPTH = 4;

    private static final Set<String> USER_STUB_KEYS = Set.of("login", "id", "type", "html_url", "url");
    private static final Set<String> LABEL_STUB_KEYS = Set.of("name", "id", "color", "default", "description", "url");
    private static final List<String> PRIORITY_KEYS = List.of(
        "number", "id", "sha", "title", "name", "full_name", "tag_name",
        "state", "status", "conclusion", "draft", "merged", "mergeable", "mergeable_state",
        "private", "default_branch", "total_count",
        "user", "author", "committer", "head", "base",
        "assignees", "requested_reviewers", "labels", "milestone", "commit", "message",
        "html_url", "url",
        "created_at", "updated_at", "merged_at", "closed_at", "published_at");

    private GitHubObjectFormatter() {
    }

    static Rendered render(JsonNode object, int budget) {
        Map<String, JsonNode> fields = meaningfulFields(object);
        if (fields.isEmpty()) {
            return new Rendered("Empty object.", false);
        }

        List<String> orderedKeys = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String key : PRIORITY_KEYS) {
            if (fields.containsKey(key) && seen.add(key)) {
                orderedKeys.add(key);
            }
        }
        for (String key : fields.keySet()) {
            if (LONG_TEXT_KEY_SET.contains(key) && fields.get(key).isTextual()) continue;
            if (seen.add(key)) {
                orderedKeys.add(key);
            }
        }

        List<String> longKeys = new ArrayList<>();
        for (String key : LONG_TEXT_KEYS) {
            JsonNode val = fields.get(key);
            if (val != null && val.isTextual() && !val.asText().isEmpty()) {
                longKeys.add(key);
            }
        }

        StringBuilder out = new StringBuilder();
        boolean truncated = false;

        // First render metadata and nested fields; reserve minimal space for long text if present.
        int reserveForLong = longKeys.isEmpty() ? 0 : Math.min(budget / 3, 2048);
        int metaBudget = Math.max(budget - reserveForLong, budget / 2);

        for (String key : orderedKeys) {
            JsonNode value = fields.get(key);
            int remaining = (longKeys.isEmpty() ? budget : metaBudget) - out.length();
            if (remaining <= 0) {
                truncated = true;
                break;
            }
            int sep = out.isEmpty() ? 0 : 1;
            if (remaining <= sep) {
                truncated = true;
                break;
            }
            Rendered fieldRendered = renderDetailField(key, value, remaining - sep, 0);
            if (fieldRendered.text().isEmpty()) continue;
            if (out.length() + sep + fieldRendered.text().length() > (longKeys.isEmpty() ? budget : metaBudget)) {
                String clipped = clip(fieldRendered.text(), Math.max(0, remaining - sep));
                if (!clipped.isEmpty()) {
                    if (sep > 0) out.append('\n');
                    out.append(clipped);
                }
                truncated = true;
                break;
            }
            if (sep > 0) out.append('\n');
            out.append(fieldRendered.text());
            truncated |= fieldRendered.truncated();
        }

        for (String key : longKeys) {
            String rawText = fields.get(key).asText();
            String prefix = (out.isEmpty() ? "" : "\n\n") + key + ":\n";
            int remaining = budget - out.length();
            if (remaining <= prefix.length()) {
                truncated = true;
                break;
            }
            int textBudget = remaining - prefix.length();
            out.append(prefix);
            if (rawText.length() > textBudget) {
                out.append(clip(rawText, textBudget));
                truncated = true;
                break;
            }
            out.append(rawText);
        }

        return new Rendered(out.toString(), truncated);
    }

    private static Rendered renderDetailField(String key, JsonNode value, int budget, int depth) {
        if (value == null || value.isNull()) return new Rendered("", false);
        String indent = "  ".repeat(depth);

        if (value.isValueNode()) {
            String formatted = "number".equals(key) && value.isIntegralNumber()
                ? "#" + value.asText()
                : scalarText(value);
            return boundLine(indent + key + ": " + formatted, budget);
        }

        if (value.isObject()) {
            String compact = compactObject(key, value);
            if (compact != null) {
                return boundLine(indent + key + ": " + compact, budget);
            }
            if (depth >= MAX_DEPTH) {
                String fallback = compactScalarFields(meaningfulFields(value), 6);
                return boundLine(indent + key + ": " + (fallback.isEmpty() ? "{}" : fallback), budget);
            }
            Map<String, JsonNode> children = meaningfulFields(value);
            if (children.isEmpty()) return new Rendered("", false);
            StringBuilder out = new StringBuilder(indent).append(key).append(':');
            boolean truncated = false;
            for (var entry : children.entrySet()) {
                int remaining = budget - out.length() - 1;
                if (remaining <= 0) {
                    truncated = true;
                    break;
                }
                Rendered child = renderDetailField(entry.getKey(), entry.getValue(), remaining, depth + 1);
                if (child.text().isEmpty()) continue;
                out.append('\n').append(child.text());
                truncated |= child.truncated();
            }
            return new Rendered(out.toString(), truncated);
        }

        if (value.isArray()) {
            if (value.isEmpty()) return new Rendered("", false);
            String compactArray = compactStubOrScalarArray(value);
            if (compactArray != null) {
                return boundLine(indent + key + ": " + compactArray, budget);
            }
            String header = indent + key + " (" + value.size() + "):";
            int remaining = budget - header.length() - 1;
            if (remaining <= 0) {
                return new Rendered(clip(header, budget), true);
            }
            Rendered items = GitHubListFormatter.render(value, indent + "  ", true, remaining);
            return new Rendered(header + "\n" + items.text(), items.truncated());
        }

        return new Rendered("", false);
    }

    private static String compactObject(String key, JsonNode obj) {
        Map<String, JsonNode> fields = meaningfulFields(obj);
        if (fields.isEmpty()) return null;

        // Compact GitHub user stub (e.g. user / author / committer with login).
        String login = textField(fields, "login");
        if (login != null && USER_STUB_KEYS.containsAll(fields.keySet())) {
            return login;
        }

        // Compact Git ref stub (e.g. head / base with ref).
        String ref = textField(fields, "ref");
        if (ref != null && ("head".equals(key) || "base".equals(key))) {
            StringBuilder out = new StringBuilder(ref);
            String sha = textField(fields, "sha");
            if (sha != null) out.append(" (").append(shortSha(sha)).append(')');
            JsonNode repo = fields.get("repo");
            if (repo != null && repo.isObject()) {
                String fullName = textField(meaningfulFields(repo), "full_name");
                if (fullName != null) out.append(" [").append(fullName).append(']');
            }
            return out.toString();
        }

        // Compact milestone stub.
        String title = textField(fields, "title");
        if (title != null && "milestone".equals(key)) {
            String state = textField(fields, "state");
            return state == null ? title : title + " [" + state + "]";
        }

        // Compact commit sub-object (has message).
        String message = textField(fields, "message");
        if (message != null && "commit".equals(key)) {
            StringBuilder out = new StringBuilder(singleLine(message, 200));
            JsonNode author = fields.get("author");
            if (author != null && author.isObject()) {
                Map<String, JsonNode> authorFields = meaningfulFields(author);
                String name = textField(authorFields, "name");
                String date = textField(authorFields, "date");
                if (name != null) out.append(" (by ").append(name).append(date != null ? ", " + date : "").append(')');
            }
            return out.toString();
        }

        // Small flat scalar object -> concise inline key=value summary.
        if (fields.size() <= MAX_INLINE_FIELDS && allScalars(fields)) {
            String inline = compactScalarFields(fields, MAX_INLINE_FIELDS);
            if (inline.length() <= 140) return inline;
        }
        return null;
    }

    private static String compactStubOrScalarArray(JsonNode array) {
        int size = array.size();
        if (size > 20) return null;
        boolean allScalar = true;
        boolean allNamedStubs = true;
        boolean allLoginStubs = true;
        for (JsonNode item : array) {
            if (!item.isValueNode()) allScalar = false;
            if (!item.isObject()) {
                allNamedStubs = false;
                allLoginStubs = false;
            } else {
                Map<String, JsonNode> fields = meaningfulFields(item);
                if (textField(fields, "name") == null || !LABEL_STUB_KEYS.containsAll(fields.keySet())) {
                    allNamedStubs = false;
                }
                if (textField(fields, "login") == null || !USER_STUB_KEYS.containsAll(fields.keySet())) {
                    allLoginStubs = false;
                }
            }
        }
        if (allScalar) {
            List<String> values = new ArrayList<>(size);
            for (JsonNode item : array) values.add(singleLine(scalarText(item), 80));
            String joined = String.join(", ", values);
            return joined.length() <= 180 ? joined : null;
        }
        if (allNamedStubs) {
            List<String> names = new ArrayList<>(size);
            for (JsonNode item : array) names.add(item.get("name").asText());
            return String.join(", ", names);
        }
        if (allLoginStubs) {
            List<String> logins = new ArrayList<>(size);
            for (JsonNode item : array) logins.add(item.get("login").asText());
            return String.join(", ", logins);
        }
        return null;
    }

    private static boolean allScalars(Map<String, JsonNode> fields) {
        for (JsonNode value : fields.values()) {
            if (!value.isValueNode()) return false;
        }
        return true;
    }
}
