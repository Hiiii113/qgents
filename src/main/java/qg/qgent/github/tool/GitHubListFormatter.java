package qg.qgent.github.tool;

import com.fasterxml.jackson.databind.JsonNode;
import qg.qgent.github.tool.GitHubFormatSupport.Rendered;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static qg.qgent.github.tool.GitHubFormatSupport.LONG_TEXT_KEY_SET;
import static qg.qgent.github.tool.GitHubFormatSupport.clip;
import static qg.qgent.github.tool.GitHubFormatSupport.compactScalarFields;
import static qg.qgent.github.tool.GitHubFormatSupport.meaningfulFields;
import static qg.qgent.github.tool.GitHubFormatSupport.scalarText;
import static qg.qgent.github.tool.GitHubFormatSupport.shortSha;
import static qg.qgent.github.tool.GitHubFormatSupport.singleLine;
import static qg.qgent.github.tool.GitHubFormatSupport.textField;

final class GitHubListFormatter {
    private static final int MAX_LIST_SNIPPET = 160;
    private static final int MAX_BODY_PREVIEW = 200;
    private static final int MAX_LIST_ITEMS_WITH_BODY_PREVIEWS = 10;

    private GitHubListFormatter() {
    }

    static Rendered render(JsonNode array, String indent, boolean includeInlinePatch, int budget) {
        if (array.isEmpty()) {
            return new Rendered(indent.isEmpty() ? "Empty list (0 items)." : indent + "(empty)", false);
        }
        StringBuilder out = new StringBuilder();
        int total = array.size();
        boolean includeBodyPreview = !includeInlinePatch && total <= MAX_LIST_ITEMS_WITH_BODY_PREVIEWS;
        for (int i = 0; i < total; i++) {
            JsonNode item = array.get(i);
            String line = formatListEntry(item, indent, includeInlinePatch, includeBodyPreview);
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

    private static String formatListEntry(
        JsonNode item, String indent, boolean includeInlinePatch, boolean includeBodyPreview) {
        if (item == null || item.isNull()) return indent + "- null";
        if (!item.isObject()) return indent + "- " + singleLine(scalarText(item), MAX_LIST_SNIPPET);

        Map<String, JsonNode> fields = meaningfulFields(item);
        if (fields.isEmpty()) return indent + "- {}";

        List<String> parts = new ArrayList<>();
        Set<String> used = new LinkedHashSet<>();

        String identity = extractIdentity(fields, used);
        if (identity != null) parts.add(identity);

        String summary = extractSummary(fields, used, includeBodyPreview);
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
        } else if (includeBodyPreview && !used.contains("body")) {
            String body = textField(fields, "body");
            if (body != null) {
                line += " | Body: " + bodyPreview(body);
            }
        }
        return line;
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

    private static String extractSummary(
        Map<String, JsonNode> fields, Set<String> used, boolean includeBodyPreview) {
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
        // Use the body as the primary summary when the item has no title (e.g. comments).
        String body = textField(fields, "body");
        if (body != null) {
            used.add("body");
            return includeBodyPreview ? bodyPreview(body) : singleLine(body, MAX_LIST_SNIPPET);
        }
        return null;
    }

    private static String bodyPreview(String body) {
        return clip(body.replaceAll("(?U)\\s+", " ").strip(), MAX_BODY_PREVIEW);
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

    private static String indentBlock(String text, String indent) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        return indent + normalized.replace("\n", "\n" + indent);
    }
}
