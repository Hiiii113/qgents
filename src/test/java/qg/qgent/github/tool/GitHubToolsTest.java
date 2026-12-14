package qg.qgent.github.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.client.GitHubAppClient;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.harness.tool.ToolResult;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.workspace.service.WorkSession;

class GitHubToolsTest {
    private static final String API = "https://api.github.com";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final SandboxCommands commands = mock(SandboxCommands.class);
    private final GitHubRepositoryService repositories = mock(GitHubRepositoryService.class);
    private final RestClient.Builder builder = RestClient.builder().baseUrl(API);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final WorkSession session = mock(WorkSession.class);
    private final GitHubTools tools = new GitHubTools(builder.build(), repositories, 1L, 2L, commands, session);

    @BeforeEach
    void setUp() {
        when(session.ensure()).thenReturn(3L);
    }

    private void token() {
        when(repositories.repositoryToken(1L, 2L, "owner/repo")).thenReturn(new GitHubRepositoryService.RepositoryToken("token", 42L));
    }

    private GitHubRepositoryService.CatalogRepository repository(long id) {
        return new GitHubRepositoryService.CatalogRepository(id, "owner/repo" + id, "main", "url", false, true);
    }

    @Test
    void onlyThreeToolsAndRepositorySchemaHasNoScope() {
        when(repositories.catalog(1L, 2L)).thenReturn(new GitHubRepositoryService.Catalog("ACTIVE", List.of(repository(1234567890123L))));
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        assertThat(registry.callbacks()).extracting(c -> c.name()).containsExactlyInAnyOrder("github_list_repositories", "github_request", "github_git");
        var callback = registry.callbacks().stream().filter(c -> c.name().equals("github_list_repositories")).findFirst().orElseThrow();
        assertThat(callback.inputSchema()).doesNotContain("scope", "TEAM");
        assertThat(callback.call("{}")).contains("\"providerRepositoryId\":\"1234567890123\"", "\"nextPage\":null", "\"ok\":true");
    }

    @Test
    void closesPullRequestWithPatchUsingProductionHttpClient() throws Exception {
        token();
        var github = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        github.createContext("/repos/owner/repo/pulls/44", exchange -> {
            try (exchange) {
                var body = JSON.readTree(exchange.getRequestBody());
                boolean closes = exchange.getRequestMethod().equals("PATCH") && body.path("state").asText().equals("closed");
                exchange.sendResponseHeaders(closes ? 200 : 400, -1);
            }
        });
        github.start();
        try {
            var http = GitHubAppClient.httpBuilder().baseUrl("http://127.0.0.1:" + github.getAddress().getPort()).build();
            var client = new GitHubTools(http, repositories, 1L, 2L, commands, session);
            var result = client.request("PATCH", "/repos/owner/repo/pulls/44", Map.of("state", "closed"));
            assertThat(result).containsEntry("ok", true).containsEntry("status", 200);
        } finally {
            github.stop(0);
        }
    }

    @Test
    void githubRequestOnlyParallelsReadCalls() {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        var request = registry.callbacks().stream().filter(c -> c.name().equals("github_request")).findFirst().orElseThrow();
        assertThat(request.parallel("{\"method\":\"GET\",\"path\":\"/repos/owner/repo/pulls\"}")).isTrue();
        assertThat(request.parallel("{\"method\":\"POST\",\"path\":\"/repos/owner/repo/issues\",\"body\":{}}")).isFalse();
    }

    @Test
    void pagesOnlyLocalImportsWithoutSandbox() {
        when(repositories.catalog(1L, 2L)).thenReturn(new GitHubRepositoryService.Catalog("ACTIVE", List.of(repository(42), repository(43), repository(44))));
        var first = tools.listRepositories(1, 2);
        assertThat(first).containsEntry("nextPage", 2).containsEntry("connectionStatus", "ACTIVE");
        assertThat((List<Map<String, Object>>) first.get("items")).hasSize(2).first().satisfies(item -> assertThat(item).containsEntry("providerRepositoryId", "42").containsEntry("imported", true));
        var second = tools.listRepositories(2, 2);
        assertThat(second).containsEntry("nextPage", null);
        assertThat((List<?>) second.get("items")).hasSize(1);
        verifyNoInteractions(commands, session);
    }

    @Test
    void explainsMissingConnection() {
        when(repositories.catalog(1L, 2L)).thenReturn(new GitHubRepositoryService.Catalog("NOT_CONNECTED", List.of()));
        var result = tools.listRepositories(null, null);
        assertThat(result).containsEntry("ok", true).containsEntry("connectionStatus", "NOT_CONNECTED");
        assertThat(result.get("message")).asString().contains("尚未连接");
        assertThat(result.get("nextAction")).asString().contains("团队所有者");
    }

    @Test
    void genericGetPreservesPrAndIssueDetailsWithoutLossyProjection() {
        token();
        String pr = "{\"number\":12,\"body\":\"text\",\"merged\":true,\"head\":{\"ref\":\"feature\"}}";
        String issue = "{\"number\":5,\"labels\":[{\"name\":\"bug\"}],\"assignees\":[{\"login\":\"hubot\"}]}";
        server.expect(requestTo(API + "/repos/owner/repo/pulls/12")).andExpect(header("Authorization", "Bearer token")).andRespond(withSuccess(pr, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/repos/owner/repo/issues/5")).andRespond(withSuccess(issue, MediaType.APPLICATION_JSON));
        assertThat((Map<String, Object>) tools.request("GET", "/repos/owner/repo/pulls/12", null).get("data")).containsEntry("merged", true).containsEntry("body", "text").containsEntry("head", Map.of("ref", "feature"));
        var issueResult = tools.request("GET", "/repos/owner/repo/issues/5", null);
        assertThat((Map<String, Object>) issueResult.get("data")).containsEntry("labels", List.of(Map.of("name", "bug"))).containsEntry("assignees", List.of(Map.of("login", "hubot")));
        assertThat(issueResult).doesNotContainKey("truncated");
        server.verify();
    }

    @Test
    void boundsOversizedListsKeepingIdentityFieldsAndPagination() throws Exception {
        token();
        var issues = new ArrayList<Map<String, Object>>();
        for (int number = 1; number <= 30; number++)
            issues.add(Map.of("number", number, "title", "issue " + number, "state", "open", "body", "正文".repeat(2000)));
        server.expect(requestTo(API + "/repos/owner/repo/issues?per_page=30"))
            .andRespond(withSuccess(JSON.writeValueAsString(issues), MediaType.APPLICATION_JSON)
                .header("Link", "<" + API + "/repositories/42/issues?per_page=30&page=2>; rel=\"next\""));
        var result = tools.request("GET", "/repos/owner/repo/issues?per_page=30", null);
        var data = (List<Map<String, Object>>) result.get("data");
        assertThat(result).containsEntry("ok", true).containsEntry("status", 200).containsEntry("truncated", true);
        assertThat((Map<String, Object>) result.get("pagination")).containsEntry("next", "/repos/owner/repo/issues?per_page=30&page=2");
        assertThat(data).isNotEmpty().hasSizeLessThan(issues.size());
        assertThat(data.getFirst()).containsEntry("number", 1).containsEntry("state", "open").containsKey("title");
        assertThat(result.get("nextAction")).asString().contains("per_page", "pagination.next");
        assertThat(JSON.writeValueAsString(result)).hasSizeLessThan(32 * 1024);
        assertThat(JSON.readTree(JSON.writeValueAsString(result)).get("data").isArray()).isTrue();
        server.verify();
    }

    @Test
    void clipsOversizedFieldsInSingleObjectsAndKeepsIdentityData() throws Exception {
        token();
        String body = "行\n".repeat(20000);
        var issue = new LinkedHashMap<String, Object>();
        issue.put("id", 987654321);
        issue.put("number", 7);
        issue.put("title", "长正文");
        issue.put("state", "open");
        issue.put("user", Map.of("login", "hubot"));
        issue.put("labels", List.of(Map.of("name", "bug")));
        issue.put("body", body);
        server.expect(requestTo(API + "/repos/owner/repo/issues/7"))
            .andRespond(withSuccess(JSON.writeValueAsString(issue), MediaType.APPLICATION_JSON));
        var result = tools.request("GET", "/repos/owner/repo/issues/7", null);
        var data = (Map<String, Object>) result.get("data");
        assertThat(result).containsEntry("truncated", true);
        assertThat((Map<String, Object>) result.get("pagination")).containsEntry("next", null);
        assertThat(data).containsEntry("id", 987654321).containsEntry("number", 7).containsEntry("title", "长正文").containsEntry("state", "open")
            .containsEntry("user", Map.of("login", "hubot")).containsEntry("labels", List.of(Map.of("name", "bug")));
        assertThat((String) data.get("body")).hasSizeLessThan(body.length()).contains("已截断");
        assertThat(result.get("nextAction")).asString().contains("per_page", "第 1 页");
        assertThat(JSON.writeValueAsString(result)).hasSizeLessThan(32 * 1024);
        assertThat(JSON.readTree(JSON.writeValueAsString(result)).get("data").get("body").isTextual()).isTrue();
        server.verify();
    }

    @Test
    void trimsOversizedNestedArraysAndKeepsPerItemIdentity() throws Exception {
        token();
        var files = new ArrayList<Map<String, Object>>();
        for (int index = 1; index <= 40; index++)
            files.add(Map.of("filename", "src/File" + index + ".java", "status", "modified", "patch", "@@ -1 +1 @@\n" + "-a\n+b\n".repeat(300)));
        var commit = new LinkedHashMap<String, Object>();
        commit.put("sha", "abc123");
        commit.put("commit", Map.of("message", "change"));
        commit.put("files", files);
        server.expect(requestTo(API + "/repos/owner/repo/commits/abc123"))
            .andRespond(withSuccess(JSON.writeValueAsString(commit), MediaType.APPLICATION_JSON));
        var result = tools.request("GET", "/repos/owner/repo/commits/abc123", null);
        var data = (Map<String, Object>) result.get("data");
        var kept = (List<Map<String, Object>>) data.get("files");
        assertThat(result).containsEntry("truncated", true);
        assertThat(data).containsEntry("sha", "abc123").containsEntry("commit", Map.of("message", "change"));
        assertThat(kept).isNotEmpty().hasSizeLessThan(files.size());
        assertThat(kept.getFirst()).containsEntry("filename", "src/File1.java");
        assertThat(JSON.writeValueAsString(result)).hasSizeLessThan(32 * 1024);
        server.verify();
    }

    @Test
    void createsPrAndNormalizesPagination() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/pulls")).andExpect(method(HttpMethod.POST)).andExpect(content().json("{\"title\":\"change\",\"head\":\"feat\",\"base\":\"main\"}"))
            .andRespond(withSuccess("{\"number\":12}", MediaType.APPLICATION_JSON).header("Link", "<" + API + "/repositories/42/pulls?state=all&cursor=abc>; rel=\"next\""));
        var result = tools.request("POST", "/repos/owner/repo/pulls", Map.of("title", "change", "head", "feat", "base", "main"));
        assertThat(result).containsEntry("ok", true).containsEntry("status", 200).containsEntry("data", Map.of("number", 12));
        assertThat((Map<String, Object>) result.get("pagination")).containsEntry("next", "/repos/owner/repo/pulls?state=all&cursor=abc");
        server.verify();
    }

    @Test
    void paginationCanBePassedBackAndLastPageHasNullNext() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/issues?state=all")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON).header("Link", "<" + API + "/repositories/42/issues?state=all&page=2>; rel=\"next\""));
        server.expect(requestTo(API + "/repos/owner/repo/issues?state=all&page=2")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        var first = tools.request("GET", "/repos/owner/repo/issues?state=all", null);
        String next = (String) ((Map<?, ?>) first.get("pagination")).get("next");
        assertThat(next).isEqualTo("/repos/owner/repo/issues?state=all&page=2");
        var last = tools.request("GET", next, null);
        assertThat(last).containsEntry("data", List.of());
        assertThat((Map<String, Object>) last.get("pagination")).containsEntry("next", null);
        server.verify();
    }

    @Test
    void rejectsPaginationForDifferentRepositoryOrHost() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/pulls")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON).header("Link", "<" + API + "/repositories/99/pulls?page=2>; rel=\"next\""));
        server.expect(requestTo(API + "/repos/owner/repo/issues")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON).header("Link", "<https://evil.example/repos/owner/repo/issues?page=2>; rel=\"next\""));
        assertThat(tools.request("GET", "/repos/owner/repo/pulls", null)).containsEntry("errorCode", "GITHUB_PAGINATION_UNSUPPORTED");
        assertThat(tools.request("GET", "/repos/owner/repo/issues", null)).containsEntry("errorCode", "GITHUB_PAGINATION_UNSUPPORTED");
    }

    @Test
    void deleteWithoutBodyReturnsNullData() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/labels/x")).andExpect(method(HttpMethod.DELETE)).andRespond(withStatus(HttpStatus.NO_CONTENT));
        assertThat(tools.request("DELETE", "/repos/owner/repo/labels/x", null)).containsEntry("ok", true).containsEntry("status", 204).containsEntry("data", null);
    }

    @Test
    void translatesHttpFailuresAndRetainsRetryInformation() {
        token();
        HttpStatus[] statuses = {HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND, HttpStatus.BAD_GATEWAY, HttpStatus.TOO_MANY_REQUESTS};
        String[] codes = {"GITHUB_AUTH_FAILED", "GITHUB_FORBIDDEN_OR_RATE_LIMITED", "GITHUB_NOT_FOUND_OR_INACCESSIBLE", "GITHUB_REQUEST_FAILED", "GITHUB_RATE_LIMITED"};
        for (HttpStatus status : statuses) {
            var response = withStatus(status);
            if (status == HttpStatus.TOO_MANY_REQUESTS) response.header("Retry-After", "30");
            server.expect(requestTo(API + "/repos/owner/repo")).andRespond(response);
        }
        for (int i = 0; i < statuses.length; i++) {
            var result = tools.request("GET", "/repos/owner/repo", null);
            assertThat(result).containsEntry("errorCode", codes[i]).containsEntry("httpStatus", statuses[i].value());
            if (statuses[i] == HttpStatus.TOO_MANY_REQUESTS) assertThat(result).containsEntry("retryAfterSeconds", 30L);
            else assertThat(result).doesNotContainKey("retryAfterSeconds");
        }
        server.verify();
    }

    @Test
    void networkFailureDoesNotRetryOrClaimKnownOutcome() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/issues")).andRespond(withException(new java.io.IOException("connection reset")));
        var result = tools.request("POST", "/repos/owner/repo/issues", Map.of("title", "test"));
        assertThat(result).containsEntry("errorCode", "GITHUB_REQUEST_FAILED").doesNotContainKey("httpStatus");
        assertThat(result.get("nextAction")).asString().contains("先查询确认");
        server.verify();
    }

    @Test
    void importAccessAndConfigurationFailuresAreExplicit() {
        when(repositories.repositoryToken(1L, 2L, "owner/repo")).thenThrow(new ApiException(HttpStatus.BAD_REQUEST, "REPOSITORY_NOT_IMPORTED", "请先导入"));
        assertThat(tools.request("GET", "/repos/owner/repo/pulls", null)).containsEntry("errorCode", "REPOSITORY_NOT_IMPORTED");
        assertThat(tools.git(List.of("fetch"), ".", "owner/repo")).containsEntry("errorCode", "REPOSITORY_NOT_IMPORTED");
        when(repositories.catalog(1L, 2L)).thenThrow(new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在"));
        assertThat(tools.listRepositories(null, null)).containsEntry("errorCode", "PROJECT_ACCESS_DENIED");
        doThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "GITHUB_APP_NOT_CONFIGURED", "未配置")).when(repositories).repositoryToken(1L, 2L, "owner/repo");
        assertThat(tools.request("GET", "/repos/owner/repo", null)).containsEntry("errorCode", "GITHUB_NOT_CONFIGURED");
        verifyNoInteractions(commands);
    }

    @Test
    void invalidArgumentsNeverReachRemoteServices() {
        assertThat(tools.listRepositories(0, null)).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.listRepositories(null, 101)).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.request("TRACE", "/repos/owner/repo", null)).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.request("GET", "https://evil.example/repos/owner/repo", null)).containsEntry("errorCode", "INVALID_ARGUMENT");
        assertThat(tools.request("GET", "/user/repos", null)).containsEntry("errorCode", "INVALID_ARGUMENT");
        verifyNoInteractions(repositories, commands);
    }

    @Test
    void gitFetchAndPushUseTransientAuthenticationAndReturnCommandOutcome() {
        token();
        var failure = ToolResult.ok();
        failure.put("exitCode", 1);
        when(commands.run(any(), anyString(), anyList(), anyMap())).thenReturn(failure);
        for (String operation : List.of("fetch", "push")) {
            assertThat(tools.git(List.of(operation, "origin"), "backend", "owner/repo")).isEqualTo(failure);
            verify(commands).run(eq(3L), eq("backend"), eq(List.of("git", operation, "origin")), org.mockito.ArgumentMatchers.<Map<String, String>>argThat(env -> env.get("GIT_CONFIG_VALUE_0").startsWith("AUTHORIZATION: basic ")));
        }
    }
}
