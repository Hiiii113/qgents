package qg.qgent.github.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.support.TestIds;

/** 项目代码页的 PR/Issue 汇总：分页、仓库筛选、权限与合并标记。 */
class GitHubItemServiceTest {
    private static final String API = "https://api.github.com";
    private final Long actor = TestIds.next();
    private final Long project = TestIds.next();
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final GitHubRepositoryService repositories = mock(GitHubRepositoryService.class);
    private final RestClient.Builder builder = RestClient.builder().baseUrl(API);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final AtomicLong nanos = new AtomicLong();
    private final GitHubItemCache cache = new GitHubItemCache(nanos::get);
    private final GitHubItemService service =
            new GitHubItemService(repositories, access, cache, builder.build());

    @BeforeEach
    void importedRepositories() {
        var first = repository(11, "owner/one");
        var second = repository(22, "owner/two");
        when(repositories.projectRepositories(project)).thenReturn(List.of(first, second));
        when(repositories.resolveToken(first))
                .thenReturn(new GitHubRepositoryService.RepositoryToken("token-11", 11L));
        when(repositories.resolveToken(second))
                .thenReturn(new GitHubRepositoryService.RepositoryToken("token-22", 22L));
    }

    @Test
    void aggregatesOpenPullRequestsAcrossRepositoriesAndReadsEveryPage() {
        server.expect(
                        requestTo(
                                API
                                        + "/repos/owner/one/pulls?state=open&per_page=100&page=1"))
                .andExpect(header("Authorization", "Bearer token-11"))
                .andRespond(
                        withSuccess(
                                        "["
                                                + pullRequest(1, "第一页", "2026-01-01T00:00:00Z", false)
                                                + "]",
                                        MediaType.APPLICATION_JSON)
                                .header(
                                        "Link",
                                        "<"
                                                + API
                                                + "/repos/owner/one/pulls?state=open&per_page=100&page=2>; rel=\"next\""));
        server.expect(
                        requestTo(
                                API
                                        + "/repos/owner/one/pulls?state=open&per_page=100&page=2"))
                .andRespond(
                        withSuccess(
                                "["
                                        + pullRequest(2, "第二页", "2026-01-02T00:00:00Z", true)
                                        + "]",
                                MediaType.APPLICATION_JSON));
        server.expect(
                        requestTo(
                                API
                                        + "/repos/owner/two/pulls?state=open&per_page=100&page=1"))
                .andExpect(header("Authorization", "Bearer token-22"))
                .andRespond(
                        withSuccess(
                                "["
                                        + pullRequest(3, "另一个仓库", "2026-01-03T00:00:00Z", false)
                                        + "]",
                                MediaType.APPLICATION_JSON));

        var items = service.pullRequests(actor, project, null, null, false);

        assertThat(items).hasSize(3);
        assertThat(items)
                .extracting(GitHubItemService.PullRequestItem::repository)
                .containsExactly("owner/two", "owner/one", "owner/one");
        assertThat(items)
                .filteredOn(item -> item.number() == 2)
                .singleElement()
                .satisfies(
                        item -> {
                            assertThat(item.merged()).isTrue();
                            assertThat(item.author()).isEqualTo("dev");
                            assertThat(item.htmlUrl()).endsWith("/pull/2");
                        });
        server.verify();
    }

    @Test
    void filtersToOneRepositoryAndExcludesPullRequestsFromIssues() {
        server.expect(
                        requestTo(
                                API
                                        + "/repos/owner/one/issues?state=all&per_page=100&page=1"))
                .andRespond(
                        withSuccess(
                                        "["
                                                + issue(1, "PR 混入", "2026-01-01T00:00:00Z", true)
                                                + ","
                                                + issue(2, "Issue 一", "2026-01-02T00:00:00Z", false)
                                                + "]",
                                        MediaType.APPLICATION_JSON)
                                .header(
                                        "Link",
                                        "<"
                                                + API
                                                + "/repos/owner/one/issues?state=all&per_page=100&page=2>; rel=\"next\""));
        server.expect(
                        requestTo(
                                API
                                        + "/repos/owner/one/issues?state=all&per_page=100&page=2"))
                .andRespond(
                        withSuccess(
                                "["
                                        + issue(3, "Issue 二", "2026-01-03T00:00:00Z", false)
                                        + "]",
                                MediaType.APPLICATION_JSON));

        var items = service.issues(actor, project, 11L, "all", false);

        assertThat(items)
                .extracting(GitHubItemService.IssueItem::number)
                .containsExactly(3, 2);
        assertThat(items)
                .allSatisfy(item -> assertThat(item.repository()).isEqualTo("owner/one"));
        server.verify();
    }

    @Test
    void rejectsUnknownStateBeforeReadingAnyRepository() {
        assertThatThrownBy(() -> service.pullRequests(actor, project, null, "merged", false))
                .isInstanceOf(ApiException.class)
                .hasMessage("state 必须为 open、closed 或 all");
        verifyNoInteractions(repositories);
        server.verify();
    }

    @Test
    void rechecksProjectMembershipEvenWithCachedIssues() {
        expectIssues("open", 1);
        assertThat(service.issues(actor, project, 11L, "open", false)).hasSize(1);
        when(access.requireProjectMember(project, actor))
                .thenThrow(new ApiException(HttpStatus.NOT_FOUND, "PROJECT_NOT_FOUND", "项目不存在或不可见"));

        assertThatThrownBy(() -> service.issues(actor, project, 11L, "open", false))
                .isInstanceOfSatisfying(ApiException.class,
                        error -> assertThat(error.code()).isEqualTo("PROJECT_NOT_FOUND"));
        server.verify();
    }

    @Test
    void cachesImmutableResultsByNormalizedStateAndExpiresThreeMinutesAfterWrite() {
        expectIssues("open", 1);
        expectIssues("closed", 2);
        expectIssues("open", 3);

        var initial = service.issues(actor, project, 11L, null, false);
        assertThatThrownBy(initial::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThat(service.issues(actor, project, 11L, " OPEN ", false)).isEqualTo(initial);
        assertThat(service.issues(actor, project, 11L, "closed", false)).extracting(GitHubItemService.IssueItem::number)
                .containsExactly(2);
        nanos.addAndGet(Duration.ofSeconds(179).toNanos());
        assertThat(service.issues(actor, project, 11L, "open", false)).isEqualTo(initial);
        nanos.addAndGet(Duration.ofSeconds(1).toNanos());
        assertThat(service.issues(actor, project, 11L, "open", false)).extracting(GitHubItemService.IssueItem::number)
                .containsExactly(3);
        server.verify();
    }

    @Test
    void refreshReplacesCachedItemsAndFailureKeepsThePreviousList() {
        expectIssues("open", 1);
        expectIssues("open", 2);
        server.expect(requestTo(API + "/repos/owner/one/issues?state=open&per_page=100&page=1"))
                .andRespond(withServerError());

        assertThat(service.issues(actor, project, 11L, "open", false)).extracting(GitHubItemService.IssueItem::number)
                .containsExactly(1);
        var refreshed = service.issues(actor, project, 11L, "open", true);
        assertThat(refreshed).extracting(GitHubItemService.IssueItem::number).containsExactly(2);
        assertThat(service.issues(actor, project, 11L, "open", false)).isEqualTo(refreshed);
        assertThatThrownBy(() -> service.issues(actor, project, 11L, "open", true)).isInstanceOf(ApiException.class);
        assertThat(service.issues(actor, project, 11L, "open", false)).isEqualTo(refreshed);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void evictionDuringRefreshPreventsRepopulationOnlyForTheAffectedProject(boolean evictCurrentProject) {
        Long changedProject = evictCurrentProject ? project : TestIds.next();
        expectIssues("open", 1);
        server.expect(requestTo(API + "/repos/owner/one/issues?state=open&per_page=100&page=1"))
                .andRespond(request -> {
                    cache.evictProject(changedProject);
                    return withSuccess("[" + issue(2, "Issue", "2026-01-01T00:00:00Z", false) + "]",
                            MediaType.APPLICATION_JSON).createResponse(request);
                });
        if (evictCurrentProject) expectIssues("open", 3);

        service.issues(actor, project, 11L, "open", false);
        service.issues(actor, project, 11L, "open", true);
        assertThat(service.issues(actor, project, 11L, "open", false)).extracting(GitHubItemService.IssueItem::number)
                .containsExactly(evictCurrentProject ? 3 : 2);
        server.verify();
    }

    @Test
    void unparseableNextLinkFailsInsteadOfReturningTruncatedItems() {
        server.expect(
                        requestTo(
                                API
                                        + "/repos/owner/one/pulls?state=open&per_page=100&page=1"))
                .andRespond(
                        withSuccess(
                                        "[" + pullRequest(1, "第一条", "2026-01-01T00:00:00Z", false)
                                                + "]",
                                        MediaType.APPLICATION_JSON)
                                .header(
                                        "Link",
                                        "<" + API + "/repos/owner/one/pulls?state=open>; rel=\"next\""));

        assertThatThrownBy(() -> service.pullRequests(actor, project, 11L, "open", false))
                .isInstanceOf(ApiException.class)
                .hasMessage("GitHub 分页链接无法解析");
        server.verify();
    }

    private void expectIssues(String state, int number) {
        server.expect(requestTo(API + "/repos/owner/one/issues?state=" + state + "&per_page=100&page=1"))
                .andRespond(withSuccess("[" + issue(number, "Issue", "2026-01-01T00:00:00Z", false) + "]",
                        MediaType.APPLICATION_JSON));
    }

    private ProjectRepositoryEntity repository(long providerId, String fullName) {
        var repository = new ProjectRepositoryEntity();
        repository.setProviderRepositoryId(providerId);
        repository.setFullName(fullName);
        return repository;
    }

    private String pullRequest(int number, String title, String updatedAt, boolean merged) {
        return "{\"number\":"
                + number
                + ",\"title\":\""
                + title
                + "\",\"state\":\"open\",\"user\":{\"login\":\"dev\"},\"html_url\":\""
                + API
                + "/repositories/11/pull/"
                + number
                + "\",\"updated_at\":\""
                + updatedAt
                + "\""
                + (merged ? ",\"merged_at\":\"" + updatedAt + "\"" : "")
                + "}";
    }

    private String issue(int number, String title, String updatedAt, boolean pullRequest) {
        return "{\"number\":"
                + number
                + ",\"title\":\""
                + title
                + "\",\"state\":\"open\",\"user\":{\"login\":\"dev\"},\"html_url\":\""
                + API
                + "/repositories/11/issues/"
                + number
                + "\",\"updated_at\":\""
                + updatedAt
                + "\""
                + (pullRequest ? ",\"pull_request\":{\"url\":\"" + API + "/pull/1\"}" : "")
                + "}";
    }
}
