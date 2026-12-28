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
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.harness.tool.ToolRegistry;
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
        when(repositories.repositoryToken(1L, 2L, "owner/repo"))
            .thenReturn(new GitHubRepositoryService.RepositoryToken("secret-gh-token", 42L));
    }

    private GitHubRepositoryService.CatalogRepository repository(long id) {
        return new GitHubRepositoryService.CatalogRepository(
            id, "owner/repo" + id, "main", "https://github.com/owner/repo" + id, false, true);
    }

    @Test
    void registersThreeEnglishToolsAndRepositorySchemaHasNoScope() {
        when(repositories.catalog(1L, 2L))
            .thenReturn(new GitHubRepositoryService.Catalog("ACTIVE", List.of(repository(1234567890123L))));
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        assertThat(registry.callbacks())
            .extracting(ToolCallback::name)
            .containsExactlyInAnyOrder("github_list_repositories", "github_request", "github_git");
        for (ToolCallback cb : registry.callbacks()) {
            assertThat(cb.description()).isNotBlank().doesNotContain("仅列出", "调用全部", "在工作区执行");
        }
        var callback = registry.callbacks().stream()
            .filter(c -> c.name().equals("github_list_repositories"))
            .findFirst().orElseThrow();
        assertThat(callback.inputSchema().toString()).doesNotContain("scope", "TEAM");
        ToolOutput out = callback.execute("{}");
        assertThat(out.isOk()).isTrue();
        assertThat(out.text())
            .contains("owner/repo1234567890123", "1234567890123", "main")
            .doesNotContain("\"ok\":true", "Next page:");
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
            ToolOutput result = client.request("PATCH", "/repos/owner/repo/pulls/44", Map.of("state", "closed"));
            assertThat(result.isOk()).isTrue();
            assertThat(result.text()).contains("Updated", "200");
        } finally {
            github.stop(0);
        }
    }

    @Test
    void githubRequestOnlyParallelsReadCalls() {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(tools);
        var request = registry.callbacks().stream()
            .filter(c -> c.name().equals("github_request"))
            .findFirst().orElseThrow();
        assertThat(request.parallel("{\"method\":\"GET\",\"path\":\"/repos/owner/repo/pulls\"}")).isTrue();
        assertThat(request.parallel("{\"method\":\"POST\",\"path\":\"/repos/owner/repo/issues\",\"body\":{}}")).isFalse();
    }

    @Test
    void pagesOnlyLocalImportsWithoutSandbox() {
        when(repositories.catalog(1L, 2L))
            .thenReturn(new GitHubRepositoryService.Catalog("ACTIVE", List.of(repository(42), repository(43), repository(44))));
        ToolOutput first = tools.listRepositories(1, 2);
        assertThat(first.isOk()).isTrue();
        assertThat(first.text())
            .contains("owner/repo42", "42", "owner/repo43", "43", "Next page:")
            .doesNotContain("owner/repo44", "\"ok\":true");
        ToolOutput second = tools.listRepositories(2, 2);
        assertThat(second.isOk()).isTrue();
        assertThat(second.text())
            .contains("owner/repo44", "44")
            .doesNotContain("Next page:");
        verifyNoInteractions(commands, session);
    }

    @Test
    void explainsMissingAndSuspendedConnectionsInEnglish() {
        when(repositories.catalog(1L, 2L))
            .thenReturn(new GitHubRepositoryService.Catalog("NOT_CONNECTED", List.of()));
        ToolOutput missing = tools.listRepositories(null, null);
        assertThat(missing.isOk()).isTrue();
        assertThat(missing.text()).contains("NOT_CONNECTED", "Next:").doesNotContain("尚未连接");

        when(repositories.catalog(1L, 2L))
            .thenReturn(new GitHubRepositoryService.Catalog("ALL_SUSPENDED", List.of(repository(42))));
        ToolOutput suspended = tools.listRepositories(null, null);
        assertThat(suspended.isOk()).isTrue();
        assertThat(suspended.text()).contains("ALL_SUSPENDED", "owner/repo42", "Next:");
    }

    @Test
    void formatsPrAndIssueDetailsAsReadableTextPreservingBodyAndKeyFields() {
        token();
        String pr = "{\"number\":12,\"title\":\"Fix auth\",\"state\":\"closed\",\"merged\":true,"
            + "\"user\":{\"login\":\"alice\",\"avatar_url\":\"https://avatars.example/a\",\"node_id\":\"U_1\"},"
            + "\"head\":{\"ref\":\"feature\",\"sha\":\"1234567890abcdef\"},\"base\":{\"ref\":\"main\"},"
            + "\"html_url\":\"https://github.com/owner/repo/pull/12\","
            + "\"comments_url\":\"https://api.github.com/repos/owner/repo/issues/12/comments\","
            + "\"body\":\"修复登录问题的详细说明\\nLine 2\"}";
        String issue = "{\"number\":5,\"title\":\"Bug report\",\"state\":\"open\","
            + "\"labels\":[{\"name\":\"bug\",\"color\":\"d73a4a\"}],"
            + "\"assignees\":[{\"login\":\"hubot\",\"node_id\":\"U_2\"}],"
            + "\"body\":\"Steps to reproduce\"}";
        server.expect(requestTo(API + "/repos/owner/repo/pulls/12"))
            .andExpect(header("Authorization", "Bearer secret-gh-token"))
            .andRespond(withSuccess(pr, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/repos/owner/repo/issues/5"))
            .andRespond(withSuccess(issue, MediaType.APPLICATION_JSON));

        ToolOutput prOut = tools.request("GET", "/repos/owner/repo/pulls/12", null);
        assertThat(prOut.isOk()).isTrue();
        assertThat(prOut.text())
            .contains("#12", "Fix auth", "merged: true", "alice", "feature", "main",
                "https://github.com/owner/repo/pull/12", "修复登录问题的详细说明\nLine 2")
            .doesNotContain("avatar_url", "comments_url", "node_id", "\"ok\":true");

        ToolOutput issueOut = tools.request("GET", "/repos/owner/repo/issues/5", null);
        assertThat(issueOut.isOk()).isTrue();
        assertThat(issueOut.text())
            .contains("#5", "Bug report", "open", "bug", "hubot", "Steps to reproduce")
            .doesNotContain("Truncated:", "\"ok\":true");
        server.verify();
    }

    @Test
    void doesNotGuessResourceTypeOrParseJsonFromMisleadingBodyText() throws Exception {
        token();
        String misleadingBody = "Pull Request #999 merged\n{\"workflow_runs\":[{\"id\":1}]}\nHTTP 204 No Content\nError [GITHUB_RATE_LIMITED]";
        var issue = new LinkedHashMap<String, Object>();
        issue.put("number", 99);
        issue.put("title", "Parser edge case");
        issue.put("state", "open");
        issue.put("body", misleadingBody);
        server.expect(requestTo(API + "/repos/owner/repo/issues/99"))
            .andRespond(withSuccess(JSON.writeValueAsString(issue), MediaType.APPLICATION_JSON));

        ToolOutput out = tools.request("GET", "/repos/owner/repo/issues/99", null);
        assertThat(out.isOk()).isTrue();
        assertThat(out.text())
            .contains("#99", "Parser edge case", "state: open", misleadingBody)
            .doesNotContain("Deleted (HTTP 204)");
        server.verify();
    }

    @Test
    void smallIssueListsIncludeFoldedAndBoundedBodyPreviews() throws Exception {
        token();
        var issues = new ArrayList<Map<String, Object>>();
        issues.add(Map.of(
            "number", 1, "title", "Fix cache", "state", "open",
            "body", "Cache misses\r\n\t spike on startup. " + "x".repeat(300) + " Hidden tail."));
        issues.add(Map.of("number", 2, "title", "Blank body", "body", " \n\t "));
        for (int number = 3; number <= 10; number++) {
            issues.add(Map.of("number", number, "title", "Issue " + number, "body", "Brief details."));
        }
        server.expect(requestTo(API + "/repos/owner/repo/issues?per_page=10"))
            .andRespond(withSuccess(JSON.writeValueAsString(issues), MediaType.APPLICATION_JSON));

        ToolOutput result = tools.request("GET", "/repos/owner/repo/issues?per_page=10", null);
        assertThat(result.isOk()).isTrue();
        List<String> lines = result.text().lines().toList();
        assertThat(lines)
            .hasSize(10)
            .contains("- #2 Blank body")
            .endsWith("- #10 Issue 10 | Body: Brief details.");
        assertThat(lines.getFirst())
            .startsWith("- #1 Fix cache [open] | Body: Cache misses spike on startup.")
            .doesNotContain("Hidden tail", "x".repeat(201));
        server.verify();
    }

    @Test
    void formatsListsCompactlyAndBoundsOversizedListsWithPagination() throws Exception {
        token();
        // Compact list: body is omitted in list view so 30 issues with long bodies stay concise.
        var issues = new ArrayList<Map<String, Object>>();
        for (int number = 1; number <= 30; number++) {
            issues.add(Map.of(
                "number", number,
                "title", "Issue " + number,
                "state", "open",
                "user", Map.of("login", "alice"),
                "body", "正文".repeat(2000)));
        }
        // Truly oversized list (hundreds of items exceeding 32 KiB) must be bounded with truncation notice + next link.
        var huge = new ArrayList<Map<String, Object>>();
        for (int number = 1; number <= 600; number++) {
            huge.add(Map.of(
                "number", number,
                "title", "Very long issue title number " + number + " " + "detail ".repeat(12),
                "state", "open",
                "user", Map.of("login", "contributor-" + number)));
        }
        server.expect(requestTo(API + "/repos/owner/repo/issues?per_page=30"))
            .andRespond(withSuccess(JSON.writeValueAsString(issues), MediaType.APPLICATION_JSON)
                .header("Link", "<" + API + "/repositories/42/issues?per_page=30&page=2>; rel=\"next\""));
        server.expect(requestTo(API + "/repos/owner/repo/issues?per_page=100"))
            .andRespond(withSuccess(JSON.writeValueAsString(huge), MediaType.APPLICATION_JSON)
                .header("Link", "<" + API + "/repositories/42/issues?per_page=100&page=2>; rel=\"next\""));

        ToolOutput compact = tools.request("GET", "/repos/owner/repo/issues?per_page=30", null);
        assertThat(compact.isOk()).isTrue();
        assertThat(compact.text())
            .contains("#1", "Issue 1", "open", "#30", "Issue 30", "Next page: /repos/owner/repo/issues?per_page=30&page=2")
            .doesNotContain("正文正文正文");

        ToolOutput bounded = tools.request("GET", "/repos/owner/repo/issues?per_page=100", null);
        assertThat(bounded.isOk()).isTrue();
        assertThat(bounded.text().length()).isLessThanOrEqualTo(32 * 1024);
        assertThat(bounded.text())
            .contains("#1", "open", "Next page: /repos/owner/repo/issues?per_page=100&page=2", "Truncated:", "per_page")
            .doesNotContain("#600");
        server.verify();
    }

    @Test
    void clipsOversizedSingleObjectBodyWhileKeepingIdentityMetadata() throws Exception {
        token();
        String body = "行😀\n".repeat(15000);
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

        ToolOutput result = tools.request("GET", "/repos/owner/repo/issues/7", null);
        assertThat(result.isOk()).isTrue();
        assertThat(result.text().length()).isLessThanOrEqualTo(32 * 1024);
        assertThat(result.text())
            .contains("987654321", "#7", "长正文", "open", "hubot", "bug", "Truncated:")
            .doesNotContain("Next page:");
        // Verify no broken UTF-16 surrogate pair from clipping.
        String text = result.text();
        for (int i = 0; i < text.length(); i++) {
            if (Character.isHighSurrogate(text.charAt(i))) {
                assertThat(i + 1).isLessThan(text.length());
                assertThat(Character.isLowSurrogate(text.charAt(i + 1))).isTrue();
                i++;
            }
        }
        server.verify();
    }

    @Test
    void trimsOversizedNestedArraysAndKeepsPerItemIdentity() throws Exception {
        token();
        var files = new ArrayList<Map<String, Object>>();
        for (int index = 1; index <= 80; index++) {
            files.add(Map.of(
                "filename", "src/File" + index + ".java",
                "status", "modified",
                "patch", "@@ -1 +1 @@\n" + "-a\n+b\n".repeat(300)));
        }
        var commit = new LinkedHashMap<String, Object>();
        commit.put("sha", "abc1234567890");
        commit.put("commit", Map.of("message", "change"));
        commit.put("files", files);
        server.expect(requestTo(API + "/repos/owner/repo/commits/abc1234567890"))
            .andRespond(withSuccess(JSON.writeValueAsString(commit), MediaType.APPLICATION_JSON));

        ToolOutput result = tools.request("GET", "/repos/owner/repo/commits/abc1234567890", null);
        assertThat(result.isOk()).isTrue();
        assertThat(result.text().length()).isLessThanOrEqualTo(32 * 1024);
        assertThat(result.text())
            .contains("abc1234567890", "change", "src/File1.java", "modified", "Truncated:")
            .doesNotContain("src/File80.java");
        server.verify();
    }

    @Test
    void rendersUnknownAndUncommonResourcesAsReadableOutline() throws Exception {
        token();
        String unknownObject = "{\"region\":\"us-east\",\"metrics\":{\"p99Ms\":142,\"errorRate\":0.01},"
            + "\"alerts\":[{\"code\":\"HIGH_LATENCY\",\"severity\":\"warn\",\"owner\":\"sre\"}]}";
        String unknownArray = "[{\"code\":\"A1\",\"tier\":\"gold\"},{\"code\":\"B2\",\"tier\":\"silver\"}]";
        server.expect(requestTo(API + "/repos/owner/repo/custom/stats"))
            .andRespond(withSuccess(unknownObject, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/repos/owner/repo/custom/rules"))
            .andRespond(withSuccess(unknownArray, MediaType.APPLICATION_JSON));

        ToolOutput objOut = tools.request("GET", "/repos/owner/repo/custom/stats", null);
        assertThat(objOut.isOk()).isTrue();
        assertThat(objOut.text())
            .contains("region: us-east", "p99Ms", "142", "HIGH_LATENCY", "warn", "sre")
            .doesNotContain("\"region\":\"us-east\"");

        ToolOutput arrOut = tools.request("GET", "/repos/owner/repo/custom/rules", null);
        assertThat(arrOut.isOk()).isTrue();
        assertThat(arrOut.text())
            .contains("A1", "gold", "B2", "silver")
            .doesNotContain("{\"code\":\"A1\"");
        server.verify();
    }

    @Test
    void formatsCommentsListsWrapperCollectionsAndPutMergeResults() {
        token();
        String comments = "[{\"id\":501,\"user\":{\"login\":\"bob\"},\"body\":\"Looks good to me!\"}]";
        String runs = "{\"total_count\":2,\"workflow_runs\":[{\"id\":9001,\"name\":\"CI\",\"status\":\"completed\",\"conclusion\":\"success\"}]}";
        String merged = "{\"sha\":\"deadbeef1234567890\",\"merged\":true,\"message\":\"Pull Request successfully merged\"}";
        server.expect(requestTo(API + "/repos/owner/repo/issues/1/comments"))
            .andRespond(withSuccess(comments, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/repos/owner/repo/actions/runs"))
            .andRespond(withSuccess(runs, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/repos/owner/repo/pulls/12/merge"))
            .andExpect(method(HttpMethod.PUT))
            .andRespond(withSuccess(merged, MediaType.APPLICATION_JSON));

        ToolOutput commentsOut = tools.request("GET", "/repos/owner/repo/issues/1/comments", null);
        assertThat(commentsOut.isOk()).isTrue();
        assertThat(commentsOut.text()).contains("id:501", "Looks good to me!", "by bob");

        ToolOutput runsOut = tools.request("GET", "/repos/owner/repo/actions/runs", null);
        assertThat(runsOut.isOk()).isTrue();
        assertThat(runsOut.text()).contains("total_count: 2", "CI", "completed/success");

        ToolOutput mergeOut = tools.request("PUT", "/repos/owner/repo/pulls/12/merge", Map.of("merge_method", "squash"));
        assertThat(mergeOut.isOk()).isTrue();
        assertThat(mergeOut.text())
            .contains("Updated", "200", "deadbeef1234567890", "merged: true", "Pull Request successfully merged");
        server.verify();
    }

    @Test
    void reportsCreatedFileAndItsMetadataForPut() {
        token();
        String path = "/repos/owner/repo/contents/docs/example.md";
        server.expect(requestTo(API + path))
            .andExpect(method(HttpMethod.PUT))
            .andRespond(withStatus(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON)
                .body("""
                    {"content":{"path":"docs/example.md","sha":"blob123",
                      "html_url":"https://github.com/owner/repo/blob/main/docs/example.md"},
                      "commit":{"sha":"commit456"}}
                    """));

        ToolOutput result = tools.request("PUT", path, Map.of("message", "Add example", "content", "SGk="));

        assertThat(result.isOk()).isTrue();
        assertThat(result.text()).contains("Created", "201", "content:", "docs/example.md", "blob123",
            "https://github.com/owner/repo/blob/main/docs/example.md", "commit456");
        server.verify();
    }

    @Test
    void createsPrWithActionSummaryAndNormalizesPagination() {
        token();
        String createdPr = "{\"number\":12,\"title\":\"change\",\"state\":\"open\",\"html_url\":\"https://github.com/owner/repo/pull/12\"}";
        server.expect(requestTo(API + "/repos/owner/repo/pulls"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(content().json("{\"title\":\"change\",\"head\":\"feat\",\"base\":\"main\"}"))
            .andRespond(withStatus(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(createdPr)
                .header("Link", "<" + API + "/repositories/42/pulls?state=all&cursor=abc>; rel=\"next\""));

        ToolOutput result = tools.request("POST", "/repos/owner/repo/pulls", Map.of("title", "change", "head", "feat", "base", "main"));
        assertThat(result.isOk()).isTrue();
        assertThat(result.text())
            .contains("Created", "201", "#12", "change", "https://github.com/owner/repo/pull/12",
                "Next page: /repos/owner/repo/pulls?state=all&cursor=abc");
        server.verify();
    }

    @Test
    void paginationCanBePassedBackAndLastPageHasNoNextLine() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/issues?state=all"))
            .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON)
                .header("Link", "<" + API + "/repositories/42/issues?state=all&page=2>; rel=\"next\""));
        server.expect(requestTo(API + "/repos/owner/repo/issues?state=all&page=2"))
            .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        ToolOutput first = tools.request("GET", "/repos/owner/repo/issues?state=all", null);
        assertThat(first.isOk()).isTrue();
        assertThat(first.text()).contains("Next page: /repos/owner/repo/issues?state=all&page=2");

        String nextLine = first.text().lines()
            .filter(line -> line.startsWith("Next page: "))
            .findFirst().orElseThrow()
            .substring("Next page: ".length());
        ToolOutput last = tools.request("GET", nextLine, null);
        assertThat(last.isOk()).isTrue();
        assertThat(last.text()).contains("Empty list").doesNotContain("Next page:");
        server.verify();
    }

    @Test
    void rejectsPaginationForDifferentRepositoryOrHost() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/pulls"))
            .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON)
                .header("Link", "<" + API + "/repositories/99/pulls?page=2>; rel=\"next\""));
        server.expect(requestTo(API + "/repos/owner/repo/issues"))
            .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON)
                .header("Link", "<https://evil.example/repos/owner/repo/issues?page=2>; rel=\"next\""));

        ToolOutput wrongRepo = tools.request("GET", "/repos/owner/repo/pulls", null);
        assertThat(wrongRepo.isFailed()).isTrue();
        assertThat(wrongRepo.errorCode()).isEqualTo("GITHUB_PAGINATION_UNSUPPORTED");

        ToolOutput wrongHost = tools.request("GET", "/repos/owner/repo/issues", null);
        assertThat(wrongHost.isFailed()).isTrue();
        assertThat(wrongHost.errorCode()).isEqualTo("GITHUB_PAGINATION_UNSUPPORTED");
    }

    @Test
    void deleteWithoutBodyReturnsConciseEmptyResult() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/labels/x"))
            .andExpect(method(HttpMethod.DELETE))
            .andRespond(withStatus(HttpStatus.NO_CONTENT));

        ToolOutput out = tools.request("DELETE", "/repos/owner/repo/labels/x", null);
        assertThat(out.isOk()).isTrue();
        assertThat(out.text()).contains("Deleted", "204");
        server.verify();
    }

    @Test
    void translatesHttpFailuresAndRetainsStatusAndRetryInformation() {
        token();
        HttpStatus[] statuses = {
            HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND,
            HttpStatus.BAD_GATEWAY, HttpStatus.TOO_MANY_REQUESTS
        };
        String[] codes = {
            "GITHUB_AUTH_FAILED", "GITHUB_FORBIDDEN_OR_RATE_LIMITED", "GITHUB_NOT_FOUND_OR_INACCESSIBLE",
            "GITHUB_REQUEST_FAILED", "GITHUB_RATE_LIMITED"
        };
        for (HttpStatus status : statuses) {
            var response = withStatus(status);
            if (status == HttpStatus.TOO_MANY_REQUESTS) response.header("Retry-After", "30");
            server.expect(requestTo(API + "/repos/owner/repo")).andRespond(response);
        }
        for (int i = 0; i < statuses.length; i++) {
            ToolOutput result = tools.request("GET", "/repos/owner/repo", null);
            assertThat(result.isFailed()).isTrue();
            assertThat(result.errorCode()).isEqualTo(codes[i]);
            assertThat(result.text()).contains(codes[i], "HTTP " + statuses[i].value(), "Next:");
            if (statuses[i] == HttpStatus.TOO_MANY_REQUESTS) {
                assertThat(result.text()).contains("30s");
            } else {
                assertThat(result.text()).doesNotContain("retry after");
            }
        }
        server.verify();
    }

    @Test
    void networkFailureDoesNotRetryOrClaimKnownOutcome() {
        token();
        server.expect(requestTo(API + "/repos/owner/repo/issues"))
            .andRespond(withException(new java.io.IOException("connection reset")));
        ToolOutput result = tools.request("POST", "/repos/owner/repo/issues", Map.of("title", "test"));
        assertThat(result.isFailed()).isTrue();
        assertThat(result.errorCode()).isEqualTo("GITHUB_REQUEST_FAILED");
        assertThat(result.text())
            .contains("GITHUB_REQUEST_FAILED", "Next:")
            .doesNotContain("HTTP ");
        server.verify();
    }

    @Test
    void importAccessAndConfigurationFailuresAreExplicit() {
        when(repositories.repositoryToken(1L, 2L, "owner/repo"))
            .thenThrow(new ApiException(HttpStatus.BAD_REQUEST, "REPOSITORY_NOT_IMPORTED", "请先将目标仓库导入当前项目"));
        ToolOutput notImported = tools.request("GET", "/repos/owner/repo/pulls", null);
        assertThat(notImported.errorCode()).isEqualTo("REPOSITORY_NOT_IMPORTED");
        assertThat(notImported.text())
            .contains("Repository is not imported")
            .doesNotContain("仓库");
        assertThat(tools.git(List.of("fetch"), ".", "owner/repo").errorCode()).isEqualTo("REPOSITORY_NOT_IMPORTED");

        when(repositories.catalog(1L, 2L))
            .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或不可见"));
        ToolOutput denied = tools.listRepositories(null, null);
        assertThat(denied.errorCode()).isEqualTo("PROJECT_ACCESS_DENIED");
        assertThat(denied.text())
            .contains("Project does not exist or is not accessible")
            .doesNotContain("项目");

        doThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "GITHUB_APP_NOT_CONFIGURED", "Not configured"))
            .when(repositories).repositoryToken(1L, 2L, "owner/repo");
        assertThat(tools.request("GET", "/repos/owner/repo", null).errorCode()).isEqualTo("GITHUB_NOT_CONFIGURED");
        verifyNoInteractions(commands);
    }

    @Test
    void invalidArgumentsNeverReachRemoteServices() {
        assertThat(tools.listRepositories(0, null).errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(tools.listRepositories(null, 101).errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(tools.request("TRACE", "/repos/owner/repo", null).errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(tools.request("GET", "https://evil.example/repos/owner/repo", null).errorCode()).isEqualTo("INVALID_ARGUMENT");
        assertThat(tools.request("GET", "/user/repos", null).errorCode()).isEqualTo("INVALID_ARGUMENT");
        verifyNoInteractions(repositories, commands);
    }

    @Test
    void gitFetchAndPushUseTransientAuthenticationAndFormatCommandOutcomeWithRedaction() {
        token();
        ToolOutput nonZero = ToolOutput.ok(
            "Exit code: 1\n\nstderr:\nfatal: remote rejected (token secret-gh-token)");
        when(commands.run(any(), anyString(), anyList(), anyMap())).thenReturn(nonZero);

        for (String operation : List.of("fetch", "push")) {
            ToolOutput out = tools.git(List.of(operation, "origin"), "backend", "owner/repo");
            assertThat(out.isOk()).isTrue();
            assertThat(out.text())
                .contains("Exit code: 1", "stderr:", "fatal: remote rejected")
                .doesNotContain("stdout:", "secret-gh-token", "\"ok\":true");
            verify(commands).run(
                eq(3L),
                eq("backend"),
                eq(List.of("git", operation, "origin")),
                org.mockito.ArgumentMatchers.<Map<String, String>>argThat(
                    env -> env.get("GIT_CONFIG_VALUE_0").startsWith("AUTHORIZATION: basic ")));
        }

        ToolOutput failed = ToolOutput.errorRaw(
            "TOOL_EXECUTION_TIMED_OUT",
            "Status: TIMED_OUT\nError: Command timed out\n\nstdout:\npartial output\n\n[Truncated: showing redacted tail (1 line, 14 bytes). Full log is not saved in sandbox for credentialed commands.]");
        when(commands.run(any(), anyString(), anyList(), anyMap())).thenReturn(failed);

        ToolOutput timedOut = tools.git(List.of("fetch", "origin"), "backend", "owner/repo");
        assertThat(timedOut.isFailed()).isTrue();
        assertThat(timedOut.errorCode()).isEqualTo("TOOL_EXECUTION_TIMED_OUT");
        assertThat(timedOut.text())
            .contains("TIMED_OUT", "partial output", "Truncated")
            .doesNotContain("stderr:");
    }
}
