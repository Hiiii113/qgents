package qg.qgent.github.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.client.GitHubApiException;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.harness.tool.ParallelTool;
import qg.qgent.harness.tool.Tool;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolParam;
import qg.qgent.harness.tool.ToolResult;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.workspace.service.WorkSession;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 仅操作本项目导入仓库的清单、REST API 与认证 Git 命令。 */
public class GitHubTools {
    private static final Pattern REPOSITORY = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");
    private static final Pattern REPOSITORY_PATH = Pattern.compile("^/repos/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)(?:/|\\?|$)");
    private static final Pattern NEXT_LINK = Pattern.compile("<([^>]+)>;\\s*rel=\"next\"");
    private static final Set<HttpMethod> ALLOWED_METHODS = Set.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PATCH, HttpMethod.PUT, HttpMethod.DELETE);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final RestClient http;
    private final GitHubRepositoryService repositories;
    private final Long actor;
    private final Long projectId;
    private final SandboxCommands commands;
    private final WorkSession session;

    public GitHubTools(RestClient http, GitHubRepositoryService repositories, Long actor, Long projectId,
                       SandboxCommands commands, WorkSession session) {
        this.http = http;
        this.repositories = repositories;
        this.actor = actor;
        this.projectId = projectId;
        this.commands = commands;
        this.session = session;
    }

    @ParallelTool
    @Tool(
        name = "github_list_repositories",
        description = "List repositories imported into the current project without starting a sandbox. "
            + "Supports 1-based page and perPage (1-100, default 30).")
    public ToolOutput listRepositories(
        @ToolParam(description = "1-based page number (default 1)", required = false) Integer page,
        @ToolParam(description = "Items per page, 1-100 (default 30)", required = false) Integer perPage) {
        try {
            int current = page == null ? 1 : page;
            int size = perPage == null ? 30 : perPage;
            if (current < 1) throw invalid("page must be >= 1");
            if (size < 1 || size > 100) throw invalid("perPage must be between 1 and 100");
            var catalog = repositories.catalog(actor, projectId);
            var items = catalog.items();
            int from = (int) Math.min((long) (current - 1) * size, items.size());
            int to = Math.min(from + size, items.size());
            var pageItems = items.subList(from, to);
            return ToolOutput.ok(formatRepositories(catalog.connectionStatus(), items.size(), pageItems, from, to, current, size));
        } catch (RuntimeException e) {
            return error(e);
        }
    }

    @ParallelTool(argument = "method", value = "GET")
    @Tool(
        name = "github_request",
        description = "Call GitHub REST API for repositories imported into the current project. "
            + "Supports GET, POST, PATCH, PUT, and DELETE with a relative /repos/owner/repo... path (no absolute URLs). "
            + "Returns readable text with Next page path when available; oversized output is bounded with a truncation notice. "
            + "Read-only GET calls may run in parallel; write calls run serially.")
    public ToolOutput request(
        @ToolParam(description = "HTTP method: GET, POST, PATCH, PUT, or DELETE") String method,
        @ToolParam(description = "Relative GitHub API path under /repos/owner/repo (may include query string)") String path,
        @ToolParam(description = "Optional JSON request body", required = false) Map<String, Object> body) {
        try {
            HttpMethod verb = httpMethod(method);
            if (path == null || path.contains("..") || path.contains("://") || path.contains("#")) {
                throw invalid("Unsupported GitHub API path");
            }
            Matcher match = REPOSITORY_PATH.matcher(path);
            if (!match.find()) {
                throw invalid("Use a /repos/owner/repo path; list imported repositories with github_list_repositories");
            }
            String repository = match.group(1);
            var credential = token(repository);
            Raw raw = exchange(verb, path, credential.token(), body);
            if (raw.status() >= 300) throw raw.failure();
            JsonNode data = raw.body().isBlank() ? null : readJson(raw.body());
            String next = paginationNext(raw.link(), repository, credential.providerRepositoryId());
            String formatted = GitHubResponseFormatter.format(
                verb, raw.status(), data, next, GitHubResponseFormatter.MAX_RESULT_CHARS);
            return ToolOutput.ok(formatted);
        } catch (RuntimeException e) {
            return error(e);
        }
    }

    @Tool(
        name = "github_git",
        description = "Run authenticated git commands in the workspace against an imported project repository "
            + "(e.g. fetch, pull, push, ls-remote). Pass git arguments without the leading 'git'; "
            + "directory is relative to the workspace root. Does not auto-commit or create PRs.")
    public ToolOutput git(
        @ToolParam(description = "Git arguments without leading 'git', e.g. [\"fetch\", \"origin\"] or [\"push\", \"origin\", \"HEAD\"]") List<String> command,
        @ToolParam(description = "Working directory relative to workspace root", required = false) String directory,
        @ToolParam(description = "Target imported repository in owner/repo format") String repository) {
        try {
            var credential = token(repository);
            if (command == null || command.isEmpty()) throw invalid("Git command must not be empty");
            String cwd = WorkSession.resolveDirectory(".", directory);
            List<String> argv = new ArrayList<>();
            argv.add("git");
            argv.addAll(command);
            ToolResult raw = commands.run(
                session.ensure(), cwd, argv, GitHubRepositoryService.gitAuthEnvironment(credential.token()));
            return formatCommandResult(raw, credential.token());
        } catch (RuntimeException e) {
            return error(e);
        }
    }

    private String formatRepositories(
        String connectionStatus,
        int total,
        List<GitHubRepositoryService.CatalogRepository> pageItems,
        int from,
        int to,
        int currentPage,
        int perPage) {
        StringBuilder out = new StringBuilder();
        String notice = connectionNotice(connectionStatus);
        if (notice != null) {
            out.append(notice);
        }
        if (pageItems.isEmpty()) {
            if (!out.isEmpty()) out.append("\n\n");
            if (total == 0) {
                out.append("Imported repositories: none.");
            } else {
                out.append("Imported repositories (page ").append(currentPage)
                    .append(", total ").append(total).append("): none on this page.");
            }
        } else {
            if (!out.isEmpty()) out.append("\n\n");
            out.append("Imported repositories (page ").append(currentPage)
                .append(", showing ").append(from + 1).append('-').append(to)
                .append(" of ").append(total).append("):");
            for (var repo : pageItems) {
                out.append("\n- ").append(repo.fullName())
                    .append(" [id=").append(Long.toString(repo.providerRepositoryId()));
                if (repo.defaultBranch() != null && !repo.defaultBranch().isBlank()) {
                    out.append(", branch=").append(repo.defaultBranch());
                }
                out.append(", ").append(repo.privateRepository() ? "private" : "public").append(']');
                if (repo.htmlUrl() != null && !repo.htmlUrl().isBlank()) {
                    out.append(' ').append(repo.htmlUrl());
                }
            }
        }
        if (to < total) {
            out.append("\n\nNext page: page=").append(currentPage + 1).append(", perPage=").append(perPage);
        }
        return out.toString();
    }

    private ToolOutput formatCommandResult(ToolResult raw, String secretToken) {
        if (raw == null) {
            return ToolOutput.error("COMMAND_FAILED", "Git command returned no result");
        }
        boolean ok = !Boolean.FALSE.equals(raw.get("ok"));
        String errorCode = raw.get("errorCode") instanceof String s && !s.isBlank() ? s : "COMMAND_FAILED";
        String errorMessage = raw.get("error") instanceof String s && !s.isBlank() ? s : "Git command failed";
        String status = raw.get("status") instanceof String s && !s.isBlank() ? s : null;
        Integer exitCode = raw.get("exitCode") instanceof Number n ? n.intValue() : null;

        StringBuilder out = new StringBuilder();
        if (!ok) {
            out.append("Error [").append(errorCode).append("]: ").append(redact(errorMessage, secretToken));
            List<String> meta = new ArrayList<>();
            if (status != null) meta.add("status: " + status);
            if (exitCode != null) meta.add("exitCode: " + exitCode);
            if (!meta.isEmpty()) out.append('\n').append(String.join(", ", meta));
        } else {
            if (status != null && !"SUCCEEDED".equals(status)) {
                out.append("status: ").append(status);
                if (exitCode != null) out.append(", exitCode: ").append(exitCode);
            } else if (exitCode != null) {
                out.append("exitCode: ").append(exitCode);
            } else {
                out.append("status: SUCCEEDED");
            }
        }

        appendStream(out, "stdout", raw.get("stdout"), secretToken);
        appendStream(out, "stderr", raw.get("stderr"), secretToken);

        String text = out.toString();
        return ok ? ToolOutput.ok(text) : ToolOutput.errorRaw(errorCode, text);
    }

    private void appendStream(StringBuilder out, String label, Object streamObj, String secretToken) {
        if (!(streamObj instanceof Map<?, ?> map)) return;
        Object rawText = map.get("text");
        if (!(rawText instanceof String text) || text.isEmpty()) return;
        boolean truncated = Boolean.TRUE.equals(map.get("truncated"));
        out.append('\n').append(label).append(truncated ? " (truncated):\n" : ":\n")
            .append(redact(text, secretToken));
    }

    private String redact(String text, String secretToken) {
        if (text == null || secretToken == null || secretToken.isEmpty()) return text;
        return text.replace(secretToken, "[REDACTED]");
    }

    private GitHubRepositoryService.RepositoryToken token(String repository) {
        if (repository == null || !REPOSITORY.matcher(repository).matches() || repository.contains("..")) {
            throw invalid("Repository name must be in owner/repo format");
        }
        return repositories.repositoryToken(actor, projectId, repository);
    }

    private HttpMethod httpMethod(String method) {
        if (method == null || method.isBlank()) throw invalid("method must be GET, POST, PATCH, PUT, or DELETE");
        HttpMethod parsed = HttpMethod.valueOf(method.trim().toUpperCase(Locale.ROOT));
        if (!ALLOWED_METHODS.contains(parsed)) throw invalid("method must be GET, POST, PATCH, PUT, or DELETE");
        return parsed;
    }

    private Raw exchange(HttpMethod method, String path, String token, Map<String, Object> body) {
        var request = http.method(method).uri(path)
            .header("Authorization", "Bearer " + token)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2026-03-10");
        if (body != null) request.body(body);
        try {
            return request.exchange((sent, response) -> {
                String content = new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8);
                var headers = response.getHeaders();
                return new Raw(response.getStatusCode().value(), headers.getFirst("Link"), content,
                    retryAfter(headers.getFirst("Retry-After")), "0".equals(headers.getFirst("X-RateLimit-Remaining")));
            });
        } catch (RestClientException e) {
            throw GitHubApiException.from(e);
        }
    }

    private Long retryAfter(String value) {
        if (value == null) return null;
        try {
            return Math.max(0, Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private JsonNode readJson(String body) {
        try {
            return JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("GitHub response is not valid JSON");
        }
    }

    /** 数字仓库路径须核对 ID 后转回已导入仓库路径，不信任分页返回的主机。 */
    private String paginationNext(String link, String repository, long providerRepositoryId) {
        if (link == null) return null;
        Matcher matcher = NEXT_LINK.matcher(link);
        if (!matcher.find()) return null;
        String url = matcher.group(1);
        int scheme = url.indexOf("://");
        if (scheme >= 0 && !url.startsWith("https://api.github.com/")) {
            throw paginationError("Next page link does not point to GitHub API");
        }
        String path = scheme < 0 ? url : url.substring(url.indexOf('/', scheme + 3));
        if (path.contains("..")) throw paginationError("Next page link is invalid");
        String expected = "/repos/" + repository;
        String suffix;
        if (path.startsWith("/repositories/")) {
            String rest = path.substring("/repositories/".length());
            int slash = rest.indexOf('/');
            String id = slash < 0 ? rest : rest.substring(0, slash);
            if (!id.equals(Long.toString(providerRepositoryId))) {
                throw paginationError("Next page link points to a different repository");
            }
            suffix = slash < 0 ? "" : rest.substring(slash);
        } else if (path.equals(expected) || path.startsWith(expected + "/") || path.startsWith(expected + "?")) {
            suffix = path.substring(expected.length());
        } else {
            throw paginationError("Unrecognized next page link");
        }
        return expected + suffix;
    }

    private ApiException paginationError(String message) {
        return new ApiException(
            HttpStatus.BAD_GATEWAY,
            "GITHUB_PAGINATION_UNSUPPORTED",
            message + "; construct query parameters manually");
    }

    private String connectionNotice(String status) {
        return switch (status) {
            case "NOT_CONNECTED" ->
                "Connection: NOT_CONNECTED - Team has not connected the GitHub App yet.\n"
                    + "Next: Ask a team owner to connect the GitHub App and authorize repositories in team settings.";
            case "ALL_SUSPENDED" ->
                "Connection: ALL_SUSPENDED - All GitHub App installations are suspended; imported records may be stale and remote access is unavailable.\n"
                    + "Next: Ask a team owner to check installation status on GitHub and resync.";
            case "PARTIALLY_SUSPENDED" ->
                "Connection: PARTIALLY_SUSPENDED - Some GitHub App installations are suspended; some imported records may be stale.";
            default -> null;
        };
    }

    private ToolOutput error(RuntimeException exception) {
        if (exception instanceof GitHubApiException failure) return githubError(failure);
        if (exception instanceof ApiException failure) {
            String code = switch (failure.code()) {
                case "PROJECT_NOT_FOUND", "TEAM_RESOURCE_NOT_FOUND" -> "PROJECT_ACCESS_DENIED";
                case "INVALID_GITHUB_ARGUMENT" -> "INVALID_ARGUMENT";
                case "GITHUB_APP_NOT_CONFIGURED", "GITHUB_APP_PRIVATE_KEY_INVALID" -> "GITHUB_NOT_CONFIGURED";
                default -> failure.code();
            };
            return errorOutput(code, failure.getMessage(), nextAction(code), failure.status().value(), null);
        }
        if (exception instanceof IllegalArgumentException) {
            return errorOutput("INVALID_ARGUMENT", exception.getMessage(), null, null, null);
        }
        throw exception;
    }

    private ToolOutput githubError(GitHubApiException failure) {
        Integer status = failure.httpStatus();
        String code;
        if (status == null) code = "GITHUB_REQUEST_FAILED";
        else if (status == 401) code = "GITHUB_AUTH_FAILED";
        else if (status == 429) code = "GITHUB_RATE_LIMITED";
        else if (status == 403) code = failure.rateLimited() ? "GITHUB_RATE_LIMITED" : "GITHUB_FORBIDDEN_OR_RATE_LIMITED";
        else if (status == 404) code = "GITHUB_NOT_FOUND_OR_INACCESSIBLE";
        else code = "GITHUB_REQUEST_FAILED";
        return errorOutput(code, message(code), nextAction(code), status, failure.retryAfterSeconds());
    }

    private String message(String code) {
        return switch (code) {
            case "GITHUB_AUTH_FAILED" -> "GitHub rejected the current App credentials";
            case "GITHUB_RATE_LIMITED" -> "GitHub API rate limit exceeded";
            case "GITHUB_FORBIDDEN_OR_RATE_LIMITED" -> "GitHub denied access (insufficient permissions or rate limited)";
            case "GITHUB_NOT_FOUND_OR_INACCESSIBLE" -> "Resource not found or inaccessible";
            default -> "GitHub request failed";
        };
    }

    private String nextAction(String code) {
        return switch (code) {
            case "PROJECT_ACCESS_DENIED" -> "Verify that the current account is a member of this project";
            case "REPOSITORY_NOT_IMPORTED" -> "Ask a project admin to import this repository in project repository settings";
            case "INSTALLATION_SUSPENDED" -> "Ask a team owner to check installation status on GitHub and resync";
            case "GITHUB_NOT_CONFIGURED" -> "Ask an administrator to configure the GitHub App and retry";
            case "GITHUB_AUTH_FAILED" -> "Ask a team owner to reconnect the GitHub App";
            case "GITHUB_RATE_LIMITED", "GITHUB_FORBIDDEN_OR_RATE_LIMITED" -> "Check GitHub App permissions or retry later";
            case "GITHUB_NOT_FOUND_OR_INACCESSIBLE" -> "Verify the repository name and GitHub App access scope";
            case "GITHUB_REQUEST_FAILED" -> "Retry later; if this was a write request, query first to check whether it succeeded";
            case "GITHUB_PAGINATION_UNSUPPORTED" -> "Construct the next page query parameters manually";
            default -> null;
        };
    }

    private ToolOutput errorOutput(String code, String message, String nextAction, Integer httpStatus, Long retryAfterSeconds) {
        StringBuilder detail = new StringBuilder(message == null || message.isBlank() ? "GitHub operation failed" : message.strip());
        List<String> meta = new ArrayList<>();
        if (httpStatus != null) meta.add("HTTP " + httpStatus);
        if (retryAfterSeconds != null) meta.add("retry after " + retryAfterSeconds + "s");
        if (!meta.isEmpty()) detail.append(" (").append(String.join(", ", meta)).append(')');
        if (nextAction != null && !nextAction.isBlank()) {
            detail.append(". Next: ").append(nextAction);
        }
        return ToolOutput.error(code, detail.toString());
    }

    private IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }

    private record Raw(int status, String link, String body, Long retryAfterSeconds, boolean rateLimited) {
        GitHubApiException failure() {
            return new GitHubApiException(status, retryAfterSeconds, rateLimited);
        }
    }
}
