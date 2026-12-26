package qg.qgent.github.tool;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.HttpMethod;
import qg.qgent.github.tool.GitHubFormatSupport.Rendered;

import static qg.qgent.github.tool.GitHubFormatSupport.clip;
import static qg.qgent.github.tool.GitHubFormatSupport.scalarText;

/**
 * Formats parsed GitHub REST JSON AST responses into concise, readable plain text
 * driven strictly by HTTP method semantics and JSON structure.
 */
final class GitHubResponseFormatter {
    static final int MAX_RESULT_CHARS = 32 * 1024;
    static final String TRUNCATION_NOTICE =
        "Truncated: output exceeded 32 KiB limit. Narrow the query or request a smaller per_page "
            + "from page 1 before following Next page so tail items are not skipped.";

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
            content = GitHubListFormatter.render(data, "", false, remaining);
        } else if (data.isObject()) {
            content = GitHubObjectFormatter.render(data, remaining);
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

}
