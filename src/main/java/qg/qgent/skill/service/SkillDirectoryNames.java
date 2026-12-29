package qg.qgent.skill.service;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

public final class SkillDirectoryNames {
    private static final int MAX_NAME_BYTES = 255;
    private static final Pattern ILLEGAL = Pattern.compile("[/\\\\:*?\"<>|\\p{Cc}]");
    private static final Pattern RESERVED = Pattern.compile(
        "(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³]) *(?:\\..*)?",
        Pattern.CASE_INSENSITIVE);

    private SkillDirectoryNames() {
    }

    public static String fromName(String name, int occurrence) {
        String base = trimEnd(ILLEGAL.matcher(name).replaceAll("").strip());
        if (base.isEmpty()) {
            base = "skill";
        } else if (RESERVED.matcher(base).matches()) {
            base = "_" + base;
        }
        String suffix = occurrence == 1 ? "" : "-" + occurrence;
        while (base.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES - suffix.length()) {
            base = base.substring(0, base.offsetByCodePoints(base.length(), -1));
        }
        base = trimEnd(base);
        if (base.isEmpty()) {
            base = "skill";
        }
        String candidate = base + suffix;
        return RESERVED.matcher(candidate).matches() ? "_" + candidate : candidate;
    }

    public static boolean isSafeSegment(String name) {
        return !name.isEmpty() && !ILLEGAL.matcher(name).find()
            && !RESERVED.matcher(name).matches() && name.equals(trimEnd(name))
            && name.getBytes(StandardCharsets.UTF_8).length <= MAX_NAME_BYTES;
    }

    private static String trimEnd(String name) {
        return name.replaceFirst("[. ]+$", "");
    }
}
