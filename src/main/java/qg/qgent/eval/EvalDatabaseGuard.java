package qg.qgent.eval;

import java.net.URI;
import java.util.Locale;

/**
 * 独立评测库守卫（遵循 ADR-0004）：防止评测数据误写入日常库，并在落库前清理 URL 凭据。
 */
public final class EvalDatabaseGuard {
    public static final String DEFAULT_DAILY_DB_NAME = "qgents";

    private EvalDatabaseGuard() {}

    public static String extractDatabaseName(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return null;
        }
        String stripped = jdbcUrl.trim();
        if (stripped.startsWith("jdbc:")) {
            stripped = stripped.substring("jdbc:".length());
        }
        int queryIdx = stripped.indexOf('?');
        if (queryIdx >= 0) {
            stripped = stripped.substring(0, queryIdx);
        }
        int lastSlash = stripped.lastIndexOf('/');
        if (lastSlash < 0 || lastSlash + 1 >= stripped.length()) {
            return null;
        }
        String dbName = stripped.substring(lastSlash + 1).trim();
        return dbName.isEmpty() ? null : dbName;
    }

    public static void requireIsolatedEvalDatabase(String jdbcUrl, String dailyDbName) {
        String dbName = extractDatabaseName(jdbcUrl);
        String forbidden =
            dailyDbName == null || dailyDbName.isBlank() ? DEFAULT_DAILY_DB_NAME : dailyDbName.trim();
        if (dbName == null) {
            throw new IllegalStateException(
                "独立评测库地址无效（无法解析数据库名），请配置 EVAL_DB_URL 或 --db-url 指向独立评测库");
        }
        if (dbName.equalsIgnoreCase(forbidden)) {
            throw new IllegalStateException(
                "禁止将评测数据写入日常库 ("
                    + forbidden
                    + ")；请遵循 ADR-0004 配置独立评测库（EVAL_DB_URL 或 --db-url，例如 qgents_eval）");
        }
    }

    public static String sanitizeUrl(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        try {
            URI uri = URI.create(url.trim());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return stripQueryAndUserInfo(url.trim());
            }
            int port = uri.getPort();
            String authority = port > 0 ? uri.getHost() + ":" + port : uri.getHost();
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            return uri.getScheme().toLowerCase(Locale.ROOT) + "://" + authority + path;
        } catch (IllegalArgumentException ignored) {
            return stripQueryAndUserInfo(url.trim());
        }
    }

    private static String stripQueryAndUserInfo(String raw) {
        String result = raw;
        int q = result.indexOf('?');
        if (q >= 0) {
            result = result.substring(0, q);
        }
        int schemeEnd = result.indexOf("://");
        if (schemeEnd >= 0) {
            int at = result.indexOf('@', schemeEnd + 3);
            int slash = result.indexOf('/', schemeEnd + 3);
            if (at > 0 && (slash < 0 || at < slash)) {
                result = result.substring(0, schemeEnd + 3) + result.substring(at + 1);
            }
        }
        return result;
    }
}
