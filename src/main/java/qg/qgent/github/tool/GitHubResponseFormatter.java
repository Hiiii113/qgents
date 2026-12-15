package qg.qgent.github.tool;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpMethod;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Formats parsed GitHub REST JSON AST responses into concise, readable plain text
 * driven strictly by HTTP method semantics and JSON structure.
 */
final class GitHubResponseFormatter {
    static final int MAX_RESULT_CHARS = 32 * 1024;
    static final String TRUNCATION_NOTICE =
        "Truncated: output exceeded 32 KiB limit. Narrow the query or request a smaller per_page "
            + "from page 1 before following Next page so tail items are not skipped.";
    private static final String CLIPPED = "… [truncated]";
    private static final int MAX_LIST_SNIPPET = 160;
    private static final int MAX_INLINE_FIELDS = 4;
    private static final int MAX_DEPTH = 4;

    private static final Set<String> NOISE_KEYS = Set.of(
        "node_id", "gravatar_id", "site_admin", "user_view_type", "_links", "performed_via_github_app");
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
    private static final List<String> LONG_TEXT_KEYS = List.of("body", "content", "patch", "diff");
    private static final Set<String> LONG_TEXT_KEY_SET = Set.copyOf(LONG_TEXT_KEYS);

    private GitHubResponseFormatter() {
    }

    static String format(HttpMethod method, int status, JsonNode data, String nextPath, int maxChars) {
        String nextFooter = nextPath == null ? "" : "\n\nNext page: " + nextPath;
        String truncFooter = "\n\n" + TRUNCATION_NOTICE;
        int fullBudget = Math.max(0, maxChars - nextFooter.length());
        int truncatedBudget = Math.max(0, maxChars - nextFooter.length() - truncFooter.length());

        Rendered rendered = renderBody(method, status, data, fullBudget);
        if (!rendered.truncated() && rendered.text().length() <= fullBudget) {
            return rendered.text() + nextFooter;
        }
        Rendered bounded = renderBody(method, status, data, truncatedBudget);
        String text = bounded.text();
        if (text.length() > truncatedBudget) {
            text = clip(text, truncatedBudget);
        }
        return text + nextFooter + truncFooter;
    }

    private static Rendered renderBody(HttpMethod method, int status, JsonNode data, int budget) {
        boolean write = method != HttpMethod.GET;
        if (data == null || data.isNull()) {
            String empty = write
                ? writeVerb(method, status) + " (HTTP " + status + ")"
                : "HTTP " + status + " (empty response)";
            return new Rendered(empty, false);
        }

        String header = write ? writeVerb(method, status) + " (HTTP " + status + ")" : null;
        int remaining = header == null ? budget : Math.max(0, budget - header.length() - 1);

        Rendered content;
        if (data.isArray()) {
            content = renderArray(data, "", false, remaining);
        } else if (data.isObject()) {
            content = renderObjectDetail(data, remaining);
        } else {
            String scalar = scalarText(data);
            if (scalar.length() > remaining) {
                content = new Rendered(clip(scalar, remaining), true);
            } else {
                content = new Rendered(scalar, false);
            }
        }

        if (header == null) return content;
        if (content.text().isEmpty()) return new Rendered(header, content.truncated());
        return new Rendered(header + "\n" + content.text(), content.truncated());
    }

    private static String writeVerb(HttpMethod method, int status) {
        if (status == 201) return "Created";
        if (method == HttpMethod.DELETE) return "Deleted";
        if (method == HttpMethod.PATCH || method == HttpMethod.PUT) return "Updated";
        if (status == 202) return "Accepted";
        return "Succeeded";
    }

    private static Rendered renderArray(JsonNode array, String indent, boolean includeInlinePatch, int budget) {
        if (array.isEmpty()) {
            return new Rendered(indent.isEmpty() ? "Empty list (0 items)." : indent + "(empty)", false);
        }
        StringBuilder out = new StringBuilder();
        int total = array.size();
        for (int i = 0; i < total; i++) {
            JsonNode item = array.get(i);
            String line = formatListEntry(item, indent, includeInlinePatch);
            int sep = out.isEmpty() ? 0 : 1;
            int remainingItems = total - i;
            String omittedNote = indent + "... (omitted " + remainingItems + " more items)";
            int reserveForOmitted = i == 0 ? 0 : omittedNote.length() + 1;
            if (out.length() + sep + line.length() > budget - reserveForOmitted) {
                if (out.isEmpty()) {
                    String clipped = clip(line, budget);
                    if (total > 1 && clipped.length() + 1 + (indent + "... (omitted " + (total - 1) + " more items)").length() <= budget) {
                        clipped = clipped + "\n" + indent + "... (omitted " + (total - 1) + " more items)";
                    }
                    return new Rendered(clipped, true);
                }
                if (out.length() + 1 + omittedNote.length() <= budget) {
                    out.append('\n').append(omittedNote);
                }
                return new Rendered(out.toString(), true);
            }
            if (sep > 0) out.append('\n');
            out.append(line);
        }
        return new Rendered(out.toString(), false);
    }

    private static String formatListEntry(JsonNode item, String indent, boolean includeInlinePatch) {
        if (item == null || item.isNull()) return indent + "- null";
        if (!item.isObject()) return indent + "- " + singleLine(scalarText(item), MAX_LIST_SNIPPET);

        Map<String, JsonNode> fields = meaningfulFields(item);
        if (fields.isEmpty()) return indent + "- {}";

        List<String> parts = new ArrayList<>();
        Set<String> used = new LinkedHashSet<>();

        String identity = extractIdentity(fields, used);
        if (identity != null) parts.add(identity);

        String summary = extractSummary(fields, used);
        if (summary != null) parts.add(summary);

        String stateTag = extractStateTag(fields, used);
        if (stateTag != null) parts.add("[" + stateTag + "]");

        String refMove = extractRefMove(fields, used);
        if (refMove != null) parts.add("(" + refMove + ")");

        String actor = extractActor(fields, used);
        if (actor != null) parts.add("by " + actor);

        String labels = extractLabels(fields, used);
        if (labels != null) parts.add("(labels: " + labels + ")");

        String diffStats = extractDiffStats(fields, used);
        if (diffStats != null) parts.add(diffStats);

        // For unknown objects with few or no standard GitHub fields, render compact key=value pairs.
        if (summary == null && stateTag == null && actor == null) {
            List<String> extras = new ArrayList<>();
            for (var entry : fields.entrySet()) {
                String key = entry.getKey();
                if (used.contains(key) || LONG_TEXT_KEY_SET.contains(key)) continue;
                String rendered = compactValue(entry.getValue());
                if (rendered != null && !rendered.isEmpty()) {
                    extras.add(key + "=" + rendered);
                    if (extras.size() >= 6) break;
                }
            }
            if (!extras.isEmpty()) {
                parts.add(String.join(", ", extras));
            }
        }

        String line = indent + "- " + (parts.isEmpty() ? "{}" : String.join(" ", parts));
        if (includeInlinePatch) {
            String patch = textField(fields, "patch");
            if (patch == null) patch = textField(fields, "diff");
            if (patch != null && !patch.isBlank()) {
                line = line + "\n" + indentBlock(patch, indent + "  ");
            }
        }
        return line;
    }

    private static Rendered renderObjectDetail(JsonNode object, int budget) {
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
            Rendered items = renderArray(value, indent + "  ", true, remaining);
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

    private static String extractIdentity(Map<String, JsonNode> fields, Set<String> used) {
        JsonNode number = fields.get("number");
        if (number != null && number.isIntegralNumber()) {
            used.add("number");
            return "#" + number.asText();
        }
        String sha = textField(fields, "sha");
        if (sha != null) {
            used.add("sha");
            return shortSha(sha);
        }
        for (String key : List.of("tag_name", "filename", "path", "full_name", "name")) {
            String value = textField(fields, key);
            if (value != null) {
                used.add(key);
                return singleLine(value, MAX_LIST_SNIPPET);
            }
        }
        String login = textField(fields, "login");
        if (login != null) {
            used.add("login");
            return "@" + login;
        }
        JsonNode id = fields.get("id");
        if (id != null && id.isValueNode()) {
            used.add("id");
            return "id:" + id.asText();
        }
        return null;
    }

    private static String extractSummary(Map<String, JsonNode> fields, Set<String> used) {
        String title = textField(fields, "title");
        if (title != null && !used.contains("title")) {
            used.add("title");
            return singleLine(title, MAX_LIST_SNIPPET);
        }
        JsonNode commit = fields.get("commit");
        if (commit != null && commit.isObject()) {
            String message = textField(meaningfulFields(commit), "message");
            if (message != null) {
                used.add("commit");
                return singleLine(message, MAX_LIST_SNIPPET);
            }
        }
        for (String key : List.of("name", "full_name", "description", "message")) {
            if (used.contains(key)) continue;
            String value = textField(fields, key);
            if (value != null) {
                used.add(key);
                return singleLine(value, MAX_LIST_SNIPPET);
            }
        }
        // Only use body snippet in lists when no dedicated title/name/message exists (e.g. comments).
        String body = textField(fields, "body");
        if (body != null && !used.contains("body")) {
            used.add("body");
            return singleLine(body, MAX_LIST_SNIPPET);
        }
        return null;
    }

    private static String extractStateTag(Map<String, JsonNode> fields, Set<String> used) {
        JsonNode merged = fields.get("merged");
        if (merged != null && merged.isBoolean() && merged.booleanValue()) {
            used.add("merged");
            used.add("state");
            return "merged";
        }
        String state = textField(fields, "state");
        if (state != null) {
            used.add("state");
            JsonNode draft = fields.get("draft");
            if (draft != null && draft.isBoolean() && draft.booleanValue()) {
                used.add("draft");
                return state + ", draft";
            }
            return state;
        }
        String status = textField(fields, "status");
        String conclusion = textField(fields, "conclusion");
        if (status != null) {
            used.add("status");
            if (conclusion != null) {
                used.add("conclusion");
                return status + "/" + conclusion;
            }
            return status;
        }
        if (conclusion != null) {
            used.add("conclusion");
            return conclusion;
        }
        return null;
    }

    private static String extractRefMove(Map<String, JsonNode> fields, Set<String> used) {
        JsonNode head = fields.get("head");
        JsonNode base = fields.get("base");
        if (head != null && head.isObject() && base != null && base.isObject()) {
            String headRef = textField(meaningfulFields(head), "ref");
            String baseRef = textField(meaningfulFields(base), "ref");
            if (headRef != null && baseRef != null) {
                used.add("head");
                used.add("base");
                return headRef + " -> " + baseRef;
            }
        }
        return null;
    }

    private static String extractActor(Map<String, JsonNode> fields, Set<String> used) {
        for (String key : List.of("user", "author")) {
            JsonNode node = fields.get(key);
            if (node != null && node.isObject()) {
                String login = textField(meaningfulFields(node), "login");
                if (login != null) {
                    used.add(key);
                    return login;
                }
            }
        }
        JsonNode commit = fields.get("commit");
        if (commit != null && commit.isObject()) {
            JsonNode author = commit.get("author");
            if (author != null && author.isObject()) {
                String name = textField(meaningfulFields(author), "name");
                if (name != null) return name;
            }
        }
        return null;
    }

    private static String extractLabels(Map<String, JsonNode> fields, Set<String> used) {
        JsonNode labels = fields.get("labels");
        if (labels == null || !labels.isArray() || labels.isEmpty()) return null;
        List<String> names = new ArrayList<>();
        for (JsonNode label : labels) {
            if (label.isTextual()) names.add(label.asText());
            else if (label.isObject() && label.hasNonNull("name")) names.add(label.get("name").asText());
        }
        if (names.isEmpty()) return null;
        used.add("labels");
        return String.join(", ", names);
    }

    private static String extractDiffStats(Map<String, JsonNode> fields, Set<String> used) {
        JsonNode additions = fields.get("additions");
        JsonNode deletions = fields.get("deletions");
        if (additions != null && additions.isIntegralNumber() && deletions != null && deletions.isIntegralNumber()) {
            used.add("additions");
            used.add("deletions");
            return "+" + additions.asText() + "/-" + deletions.asText();
        }
        return null;
    }

    private static Map<String, JsonNode> meaningfulFields(JsonNode object) {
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

    private static String compactValue(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (value.isValueNode()) return singleLine(scalarText(value), 80);
        if (value.isObject()) {
            Map<String, JsonNode> nested = meaningfulFields(value);
            if (nested.isEmpty()) return null;
            String login = textField(nested, "login");
            if (login != null) return login;
            String name = textField(nested, "name");
            if (name != null) return name;
            return compactScalarFields(nested, 3);
        }
        if (value.isArray()) {
            return "[" + value.size() + " items]";
        }
        return null;
    }

    private static boolean allScalars(Map<String, JsonNode> fields) {
        for (JsonNode value : fields.values()) {
            if (!value.isValueNode()) return false;
        }
        return true;
    }

    private static String compactScalarFields(Map<String, JsonNode> fields, int limit) {
        List<String> pairs = new ArrayList<>();
        for (var entry : fields.entrySet()) {
            if (!entry.getValue().isValueNode()) continue;
            pairs.add(entry.getKey() + "=" + singleLine(scalarText(entry.getValue()), 60));
            if (pairs.size() >= limit) break;
        }
        return String.join(", ", pairs);
    }

    private static String textField(Map<String, JsonNode> fields, String key) {
        JsonNode node = fields.get(key);
        if (node == null || !node.isTextual()) return null;
        String value = node.asText();
        return value.isBlank() ? null : value;
    }

    private static String scalarText(JsonNode node) {
        return node.isTextual() ? node.asText() : node.toString();
    }

    private static String shortSha(String sha) {
        if (sha.length() >= 12 && sha.matches("[0-9a-fA-F]+")) {
            return sha.substring(0, 7);
        }
        return sha;
    }

    private static String singleLine(String text, int maxChars) {
        String firstLine = text.replace("\r\n", "\n").replace('\r', '\n');
        int nl = firstLine.indexOf('\n');
        if (nl >= 0) firstLine = firstLine.substring(0, nl);
        String compact = firstLine.strip().replaceAll("\\s+", " ");
        if (compact.length() <= maxChars) return compact;
        return clip(compact, maxChars);
    }

    private static String indentBlock(String text, String indent) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        return indent + normalized.replace("\n", "\n" + indent);
    }

    private static Rendered boundLine(String line, int budget) {
        if (line.length() <= budget) return new Rendered(line, false);
        return new Rendered(clip(line, budget), true);
    }

    private static String clip(String text, int budget) {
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

    private record Rendered(String text, boolean truncated) {
    }
}
