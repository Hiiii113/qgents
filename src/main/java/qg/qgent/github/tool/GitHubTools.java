package qg.qgent.github.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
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
    @Tool(name = "github_list_repositories", description = "仅列出当前项目已导入的仓库，不启动沙箱。page 从 1 开始，perPage 为 1～100、默认 30；nextPage=null 表示没有下一页。")
    public ToolResult listRepositories(
        @ToolParam(description = "页码，从 1 开始", required = false) Integer page,
        @ToolParam(description = "每页条数，1～100，默认 30", required = false) Integer perPage) {
        try {
            int current = page == null ? 1 : page;
            int size = perPage == null ? 30 : perPage;
            if (current < 1) throw invalid("page 必须大于等于 1");
            if (size < 1 || size > 100) throw invalid("perPage 必须为 1～100");
            var catalog = repositories.catalog(actor, projectId);
            var items = catalog.items();
            int from = (int) Math.min((long) (current - 1) * size, items.size());
            int to = Math.min(from + size, items.size());
            ToolResult result = ToolResult.ok();
            result.put("connectionStatus", catalog.connectionStatus());
            result.put("message", connectionMessage(catalog.connectionStatus()));
            result.put("nextAction", connectionNextAction(catalog.connectionStatus()));
            result.put("items", items.subList(from, to).stream().map(this::repositoryItem).toList());
            result.put("page", current);
            result.put("perPage", size);
            result.put("nextPage", to < items.size() ? current + 1 : null);
            return result;
        } catch (RuntimeException e) {
            return error(e);
        }
    }

    @Tool(name = "github_request", description =
        "对当前项目已导入仓库调用全部 GitHub REST API 读写操作，method 支持 GET/POST/PATCH/PUT/DELETE。"
            + "查询示例：GET /repos/owner/repo/pulls?state=open、GET /repos/owner/repo/pulls/1、GET /repos/owner/repo/issues/1。"
            + "创建示例：POST /repos/owner/repo/pulls 或 POST /repos/owner/repo/issues；修改用 PATCH /repos/owner/repo/issues/1；"
            + "评论用 POST /repos/owner/repo/issues/1/comments；加标签用 POST /repos/owner/repo/issues/1/labels。"
            + "path 为相对路径，不接受绝对 URL。返回 {ok,status,data,pagination.next}，204 的 data=null；next 可直接用于下一页请求。写请求按用户任务目标决定。")
    public ToolResult request(
        @ToolParam(description = "GET/POST/PATCH/PUT/DELETE") String method,
        @ToolParam(description = "GitHub API 相对路径，可含 query") String path,
        @ToolParam(description = "JSON 请求正文", required = false) Map<String, Object> body) {
        try {
            HttpMethod verb = httpMethod(method);
            if (path == null || path.contains("..") || path.contains("://") || path.contains("#")) throw invalid("不支持的 GitHub API 路径");
            Matcher match = REPOSITORY_PATH.matcher(path);
            if (!match.find()) throw invalid("请使用 /repos/owner/repo 路径；仓库清单通过 github_list_repositories 查询");
            String repository = match.group(1);
            var credential = token(repository);
            Raw raw = exchange(verb, path, credential.token(), body);
            if (raw.status() >= 300) throw raw.failure();
            ToolResult result = ToolResult.ok();
            result.put("status", raw.status());
            result.put("data", raw.body().isBlank() ? null : read(raw.body()));
            Map<String, Object> pagination = new LinkedHashMap<>();
            pagination.put("next", paginationNext(raw.link(), repository, credential.providerRepositoryId()));
            result.put("pagination", pagination);
            return result;
        } catch (RuntimeException e) {
            return error(e);
        }
    }

    @Tool(name = "github_git", description = "在工作区执行带本项目 GitHub 认证的 Git 参数数组，覆盖 fetch、pull、push、ls-remote 等远端操作；需指定已导入仓库。command 不含开头的 git；directory 相对 Workspace 根。不会自动 commit 或创建 PR。远端写操作按用户目标决定。")
    public ToolResult git(
        @ToolParam(description = "例如 [fetch,origin] 或 [push,origin,HEAD]") List<String> command,
        @ToolParam(description = "工作区内目录", required = false) String directory,
        @ToolParam(description = "目标 owner/repo，必须已导入当前项目") String repository) {
        try {
            var credential = token(repository);
            if (command == null || command.isEmpty()) throw invalid("Git 命令不能为空");
            String cwd = WorkSession.resolveDirectory(".", directory);
            List<String> argv = new ArrayList<>();
            argv.add("git");
            argv.addAll(command);
            return commands.run(session.ensure(), cwd, argv, GitHubRepositoryService.gitAuthEnvironment(credential.token()));
        } catch (RuntimeException e) {
            return error(e);
        }
    }

    private Map<String, Object> repositoryItem(GitHubRepositoryService.CatalogRepository repository) {
        var item = new LinkedHashMap<String, Object>();
        item.put("providerRepositoryId", Long.toString(repository.providerRepositoryId()));
        item.put("fullName", repository.fullName());
        item.put("defaultBranch", repository.defaultBranch());
        item.put("htmlUrl", repository.htmlUrl());
        item.put("private", repository.privateRepository());
        item.put("imported", repository.imported());
        return item;
    }

    private GitHubRepositoryService.RepositoryToken token(String repository) {
        if (repository == null || !REPOSITORY.matcher(repository).matches() || repository.contains("..")) throw invalid("仓库名称应为 owner/repo");
        return repositories.repositoryToken(actor, projectId, repository);
    }

    private HttpMethod httpMethod(String method) {
        if (method == null || method.isBlank()) throw invalid("method 必须为 GET/POST/PATCH/PUT/DELETE");
        HttpMethod parsed = HttpMethod.valueOf(method.trim().toUpperCase(Locale.ROOT));
        if (!ALLOWED_METHODS.contains(parsed)) throw invalid("method 必须为 GET/POST/PATCH/PUT/DELETE");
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

    private Object read(String body) {
        try {
            return JSON.readValue(body, Object.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("GitHub 响应不是合法 JSON");
        }
    }

    /** 数字仓库路径须核对 ID 后转回已导入仓库路径，不信任分页返回的主机。 */
    private String paginationNext(String link, String repository, long providerRepositoryId) {
        if (link == null) return null;
        Matcher matcher = NEXT_LINK.matcher(link);
        if (!matcher.find()) return null;
        String url = matcher.group(1);
        int scheme = url.indexOf("://");
        if (scheme >= 0 && !url.startsWith("https://api.github.com/")) throw paginationError("下一页链接不是 GitHub API 地址");
        String path = scheme < 0 ? url : url.substring(url.indexOf('/', scheme + 3));
        if (path.contains("..")) throw paginationError("下一页链接不合法");
        String expected = "/repos/" + repository;
        String suffix;
        if (path.startsWith("/repositories/")) {
            String rest = path.substring("/repositories/".length());
            int slash = rest.indexOf('/');
            String id = slash < 0 ? rest : rest.substring(0, slash);
            if (!id.equals(Long.toString(providerRepositoryId))) throw paginationError("下一页链接指向其他仓库");
            suffix = slash < 0 ? "" : rest.substring(slash);
        } else if (path.equals(expected) || path.startsWith(expected + "/") || path.startsWith(expected + "?")) {
            suffix = path.substring(expected.length());
        } else throw paginationError("无法识别下一页链接");
        return expected + suffix;
    }

    private ApiException paginationError(String message) {
        return new ApiException(HttpStatus.BAD_GATEWAY, "GITHUB_PAGINATION_UNSUPPORTED", message + "，请自行构造查询参数");
    }

    private String connectionMessage(String status) {
        return switch (status) {
            case "NOT_CONNECTED" -> "团队尚未连接 GitHub App";
            case "ALL_SUSPENDED" -> "以下为本项目已导入的仓库记录；对应安装已全部暂停，记录可能过期且无法访问远端";
            case "PARTIALLY_SUSPENDED" -> "部分 GitHub App 安装已暂停，以下导入记录可能已过期";
            default -> null;
        };
    }

    private String connectionNextAction(String status) {
        return switch (status) {
            case "NOT_CONNECTED" -> "请团队所有者从团队设置连接 GitHub App 并授权仓库";
            case "ALL_SUSPENDED" -> "请团队所有者在 GitHub 检查安装状态后重新同步";
            default -> null;
        };
    }

    private ToolResult error(RuntimeException exception) {
        if (exception instanceof GitHubApiException failure) return githubError(failure);
        if (exception instanceof ApiException failure) {
            String code = switch (failure.code()) {
                case "PROJECT_NOT_FOUND", "TEAM_RESOURCE_NOT_FOUND" -> "PROJECT_ACCESS_DENIED";
                case "INVALID_GITHUB_ARGUMENT" -> "INVALID_ARGUMENT";
                case "GITHUB_APP_NOT_CONFIGURED", "GITHUB_APP_PRIVATE_KEY_INVALID" -> "GITHUB_NOT_CONFIGURED";
                default -> failure.code();
            };
            return errorResult(code, failure.getMessage(), nextAction(code), failure.status().value(), null);
        }
        if (exception instanceof IllegalArgumentException) return errorResult("INVALID_ARGUMENT", exception.getMessage(), null, null, null);
        throw exception;
    }

    private ToolResult githubError(GitHubApiException failure) {
        Integer status = failure.httpStatus();
        String code;
        if (status == null) code = "GITHUB_REQUEST_FAILED";
        else if (status == 401) code = "GITHUB_AUTH_FAILED";
        else if (status == 429) code = "GITHUB_RATE_LIMITED";
        else if (status == 403) code = failure.rateLimited() ? "GITHUB_RATE_LIMITED" : "GITHUB_FORBIDDEN_OR_RATE_LIMITED";
        else if (status == 404) code = "GITHUB_NOT_FOUND_OR_INACCESSIBLE";
        else code = "GITHUB_REQUEST_FAILED";
        return errorResult(code, message(code), nextAction(code), status, failure.retryAfterSeconds());
    }

    private String message(String code) {
        return switch (code) {
            case "GITHUB_AUTH_FAILED" -> "GitHub 拒绝了当前 App 凭证";
            case "GITHUB_RATE_LIMITED" -> "GitHub 请求超过速率限制";
            case "GITHUB_FORBIDDEN_OR_RATE_LIMITED" -> "GitHub 拒绝访问，可能是权限不足或触发限流";
            case "GITHUB_NOT_FOUND_OR_INACCESSIBLE" -> "资源不存在或无权访问";
            default -> "GitHub 请求失败";
        };
    }

    private String nextAction(String code) {
        return switch (code) {
            case "PROJECT_ACCESS_DENIED" -> "确认当前账号是该项目的成员";
            case "REPOSITORY_NOT_IMPORTED" -> "请项目管理员在项目仓库设置中导入该仓库";
            case "INSTALLATION_SUSPENDED" -> "请团队所有者在 GitHub 检查安装状态后重新同步";
            case "GITHUB_NOT_CONFIGURED" -> "请管理员配置 GitHub App 后重试";
            case "GITHUB_AUTH_FAILED" -> "请团队所有者重新连接 GitHub App";
            case "GITHUB_RATE_LIMITED", "GITHUB_FORBIDDEN_OR_RATE_LIMITED" -> "检查 App 权限或稍后重试";
            case "GITHUB_NOT_FOUND_OR_INACCESSIBLE" -> "确认仓库名称和 App 授权范围";
            case "GITHUB_REQUEST_FAILED" -> "稍后重试；写请求可能已生效，请先查询确认";
            case "GITHUB_PAGINATION_UNSUPPORTED" -> "请按已知参数自行构造下一页请求";
            default -> null;
        };
    }

    private ToolResult errorResult(String code, String message, String nextAction, Integer httpStatus, Long retryAfterSeconds) {
        ToolResult result = ToolResult.error(code, message);
        if (nextAction != null) result.put("nextAction", nextAction);
        if (httpStatus != null) result.put("httpStatus", httpStatus);
        if (retryAfterSeconds != null) result.put("retryAfterSeconds", retryAfterSeconds);
        return result;
    }

    private IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }

    private record Raw(int status, String link, String body, Long retryAfterSeconds, boolean rateLimited) {
        GitHubApiException failure() { return new GitHubApiException(status, retryAfterSeconds, rateLimited); }
    }
}
