package qg.qgent.harness.briefing;

final class BriefingSections {
    private BriefingSections() {}

    static void appendSection(StringBuilder out, String tag, String body) {
        if (!out.isEmpty()) {
            out.append("\n\n");
        }
        out.append('<').append(tag).append(">\n")
            .append(stripTrailingNewlines(body))
            .append("\n</").append(tag).append('>');
    }

    static String stripTrailingNewlines(String text) {
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        return text.substring(0, end);
    }
}
