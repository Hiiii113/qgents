package qg.qgent.github.controller;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.UriComponentsBuilder;
import qg.qgent.common.web.ApiResponse;
import qg.qgent.github.service.GitHubItemService;
import qg.qgent.github.service.GitHubRepositoryService;
import qg.qgent.github.entity.GitHubInstallationEntity;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.github.service.GitHubItemService.PullRequestItem;
import qg.qgent.github.service.GitHubItemService.IssueItem;
import qg.qgent.github.service.GitHubRepositoryService.InstallationUrl;
import qg.qgent.github.service.GitHubRepositoryService.AvailableRepository;
import java.util.List;

/**
 * 项目 GitHub App 安装管理与项目仓库导入；导入不会创建执行环境。
 */
@RestController
@RequestMapping("/api/v1")
public class GitHubRepositoryController {
    private final GitHubRepositoryService service;
    private final GitHubItemService items;
    private final String frontendWeb;

    public GitHubRepositoryController(
        GitHubRepositoryService service,
        GitHubItemService items,
        @Value("${app.frontend-url-web}") String frontendWeb) {
        this.service = service;
        this.items = items;
        this.frontendWeb = frontendWeb;
    }

    @PostMapping("/projects/{projectId}/integrations/github/installations")
    public ApiResponse<InstallationUrl> install(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId) {
        return ApiResponse.ok(service.createInstallationUrl(actor, projectId));
    }

    @GetMapping("/projects/{projectId}/integrations/github/installations")
    public ApiResponse<List<GitHubInstallationEntity>> installations(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId) {
        return ApiResponse.ok(service.listInstallations(actor, projectId));
    }

    @PostMapping("/projects/{projectId}/integrations/github/installations/{installationId}/sync")
    public ApiResponse<GitHubInstallationEntity> sync(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long installationId) {
        return ApiResponse.ok(service.sync(actor, projectId, installationId));
    }

    @GetMapping("/integrations/github/callback")
    public ResponseEntity<Void> callback(
        @RequestParam("installation_id") long installationId,
        @RequestParam(required = false) String state,
        @RequestParam(name = "setup_action", required = false) String setupAction) {
        Long projectId = service.callback(installationId, state, setupAction);
        String location =
            UriComponentsBuilder.fromUriString(frontendWeb)
                .pathSegment("projects", projectId.toString(), "code")
                .queryParam("installed", "1")
                .build()
                .toUriString();
        return ResponseEntity.status(HttpStatus.FOUND).header("Location", location).build();
    }

    @GetMapping("/projects/{projectId}/integrations/github/repositories")
    public ApiResponse<List<AvailableRepository>> available(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId) {
        return ApiResponse.ok(service.listAvailableRepositories(actor, projectId));
    }

    @GetMapping("/projects/{projectId}/repositories")
    public ApiResponse<List<ProjectRepositoryEntity>> imported(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId) {
        return ApiResponse.ok(service.listProjectRepositories(actor, projectId));
    }

    @PostMapping("/projects/{projectId}/repositories")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ProjectRepositoryEntity> importRepository(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @Valid @RequestBody ImportRequest body) {
        return ApiResponse.ok(
            service.importRepository(
                actor, projectId, body.installationId(), body.repositoryId()));
    }

    @DeleteMapping("/projects/{projectId}/repositories/{repositoryId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeRepository(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @PathVariable Long repositoryId) {
        service.removeRepository(actor, projectId, repositoryId);
    }

    @GetMapping("/projects/{projectId}/github/pull-requests")
    public ApiResponse<List<PullRequestItem>> pullRequests(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @RequestParam(required = false) Long repositoryId,
        @RequestParam(required = false) String state) {
        return ApiResponse.ok(items.pullRequests(actor, projectId, repositoryId, state));
    }

    @GetMapping("/projects/{projectId}/github/issues")
    public ApiResponse<List<IssueItem>> issues(
        @AuthenticationPrincipal Long actor,
        @PathVariable Long projectId,
        @RequestParam(required = false) Long repositoryId,
        @RequestParam(required = false) String state) {
        return ApiResponse.ok(items.issues(actor, projectId, repositoryId, state));
    }

    /**
     * installationId 是本地安装记录自增 ID，前端以十进制字符串提交。
     */
    public record ImportRequest(
        @NotNull @Schema(type = "string") Long installationId, @Positive long repositoryId) {
    }
}
