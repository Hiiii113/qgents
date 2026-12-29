package qg.qgent.github.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;
import qg.qgent.auth.service.TokenService;
import qg.qgent.common.web.ApiException;
import qg.qgent.github.client.GitHubAppClient;
import qg.qgent.github.config.GitHubAppProperties;
import qg.qgent.github.entity.GitHubInstallationEntity;
import qg.qgent.github.entity.GitHubInstallationStateEntity;
import qg.qgent.github.entity.ProjectRepositoryEntity;
import qg.qgent.github.mapper.GitHubInstallationMapper;
import qg.qgent.github.mapper.GitHubInstallationStateMapper;
import qg.qgent.github.mapper.ProjectRepositoryMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.workspace.service.WorkspaceOperationLock;
import qg.qgent.sandbox.service.SandboxSessionManager;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 用户连接 GitHub App、项目导入仓库，以及 Agent 操作所需的安装凭证。
 */
@Service
@RequiredArgsConstructor
public class GitHubRepositoryService {
    private final GitHubInstallationMapper installations;
    private final GitHubInstallationStateMapper states;
    private final ProjectRepositoryMapper repositories;
    private final ProjectAccessService access;
    private final GitHubAppClient app;
    private final GitHubAppProperties properties;
    private final TokenService tokens;
    private final ProjectDirectoryService directories;
    private final WorkspaceOperationLock locks;
    private final SandboxSessionManager sandboxSessions;
    private final GitHubItemCache itemCache;

    /**
     * 安装回调地址由 GitHub App 设置里的 Setup URL 决定，代码无法覆盖。
     */
    @Transactional
    public InstallationUrl createInstallationUrl(Long actor) {
        app.requireConfigured();
        String raw = tokens.opaque();
        var state = new GitHubInstallationStateEntity();
        state.setActorId(actor);
        state.setStateHash(tokens.hash(raw));
        state.setExpiresAt(now().plusMinutes(10));
        states.insert(state);
        String url =
            UriComponentsBuilder.fromUriString(
                    "https://github.com/apps/"
                        + properties.getSlug()
                        + "/installations/new")
                .queryParam("state", raw)
                .build()
                .encode()
                .toUriString();
        return new InstallationUrl(url);
    }

    // 读取受影响项目时也要看到取得安装行锁之前已提交的导入。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void callback(long providerId, String raw, String setupAction) {
        if (providerId <= 0) throw invalid("安装 ID 不合法");
        // GitHub 配置页更新回调不携带初始 state。
        if ((raw == null || raw.isBlank()) && "update".equals(setupAction)) {
            var installation = byProviderId(providerId);
            if (installation == null) throw invalid("安装尚未绑定账号，请从个人设置发起安装");
            refreshConnection(installation);
            return;
        }
        if (raw == null || raw.isBlank() || raw.length() > 512) throw invalid("安装回调凭据无效");
        var state = states.selectByStateHashForUpdate(tokens.hash(raw));
        if (state == null || state.getUsedAt() != null || !state.getExpiresAt().isAfter(now()))
            throw invalid("安装回调已使用或过期，请重新发起安装");
        bindInstallation(providerId, state.getActorId());
        state.setUsedAt(now());
        states.updateById(state);
    }

    private void bindInstallation(long providerId, Long actor) {
        var installation = byProviderId(providerId);
        if (installation == null) {
            installation = new GitHubInstallationEntity();
            installation.setUserId(actor);
            installation.setProviderInstallationId(providerId);
            apply(installation, app.installation(providerId));
            try {
                installations.insert(installation);
                return;
            } catch (DuplicateKeyException e) {
                // 并发回调可能在首次查找之后绑定了安装。
                installation = installations.selectByProviderIdForUpdate(providerId);
                if (installation == null) throw e;
            }
        }
        if (!actor.equals(installation.getUserId()))
            throw new ApiException(
                HttpStatus.CONFLICT, "GITHUB_INSTALLATION_USER_CONFLICT", "此安装已绑定其他账号");
        refreshConnection(installation);
    }

    public List<GitHubInstallationEntity> listInstallations(Long actor) {
        return installations.selectList(
            Wrappers.<GitHubInstallationEntity>lambdaQuery()
                .eq(GitHubInstallationEntity::getUserId, actor));
    }

    public List<AvailableRepository> listAvailableRepositories(Long actor) {
        return listInstallations(actor).stream()
            .filter(i -> !Boolean.TRUE.equals(i.getSuspended()))
            .flatMap(i ->
                app.repositories(i.getProviderInstallationId()).stream()
                    .map(r ->
                        new AvailableRepository(
                            i.getId(),
                            r.repositoryId(),
                            r.fullName(),
                            r.defaultBranch(),
                            r.htmlUrl(),
                            r.privateRepository())))
            .toList();
    }

    @Transactional
    public GitHubInstallationEntity sync(Long actor, Long installationId) {
        var installation = requireUserInstallation(actor, installationId);
        syncImports(installation);
        return installation;
    }

    public List<ProjectRepositoryEntity> listProjectRepositories(Long actor, Long projectId) {
        access.requireProjectMember(projectId, actor);
        return projectRepositories(projectId);
    }

    List<ProjectRepositoryEntity> projectRepositories(Long projectId) {
        return repositories.selectList(
            Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                .eq(ProjectRepositoryEntity::getProjectId, projectId));
    }

    /**
     * Agent 仅可列出当前项目已导入仓库，按 GitHub 仓库 ID 排序。
     */
    public Catalog catalog(Long actor, Long projectId) {
        var imported = listProjectRepositories(actor, projectId);
        if (imported.isEmpty()) return new Catalog("NOT_CONNECTED", List.of());
        var installationIds = imported.stream()
            .map(ProjectRepositoryEntity::getInstallationId)
            .collect(Collectors.toSet());
        List<CatalogRepository> items =
            imported.stream()
                .map(r ->
                    new CatalogRepository(
                        r.getProviderRepositoryId(),
                        r.getFullName(),
                        r.getDefaultBranch(),
                        r.getHtmlUrl(),
                        Boolean.TRUE.equals(r.getPrivateRepository()),
                        true))
                .sorted(Comparator.comparingLong(CatalogRepository::providerRepositoryId))
                .toList();
        return new Catalog(connectionStatus(installations.selectByIds(installationIds)), items);
    }

    private String connectionStatus(List<GitHubInstallationEntity> projectInstallations) {
        if (projectInstallations.isEmpty()) return "NOT_CONNECTED";
        long suspended =
            projectInstallations.stream()
                .filter(i -> Boolean.TRUE.equals(i.getSuspended()))
                .count();
        if (suspended == projectInstallations.size()) return "ALL_SUSPENDED";
        return suspended > 0 ? "PARTIALLY_SUSPENDED" : "ACTIVE";
    }

    @Transactional
    public ProjectRepositoryEntity importRepository(
        Long actor, Long projectId, Long installationId, long repositoryId) {
        access.requireProjectAdmin(projectId, actor);
        var installation = requireUserInstallation(actor, installationId);
        if (Boolean.TRUE.equals(installation.getSuspended())) throw invalid("GitHub App 安装已暂停");
        var remote =
            app.repositories(installation.getProviderInstallationId()).stream()
                .filter(r -> r.repositoryId() == repositoryId)
                .findFirst()
                .orElseThrow(() -> invalid("仓库不在此安装的授权范围内"));
        var existing =
            repositories.selectOne(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId)
                    .eq(
                        ProjectRepositoryEntity::getProviderRepositoryId,
                        repositoryId));
        if (existing != null) {
            itemCache.evictProject(projectId);
            return existing;
        }
        var repository = new ProjectRepositoryEntity();
        repository.setProjectId(projectId);
        repository.setInstallationId(installationId);
        apply(repository, remote);
        try {
            repositories.insert(repository);
        } catch (DuplicateKeyException e) {
            throw new ApiException(
                HttpStatus.CONFLICT, "REPOSITORY_ALREADY_IMPORTED", "仓库已导入，请刷新列表");
        }
        itemCache.evictProject(projectId);
        return repository;
    }

    // 单条删除在仓库锁释放前提交，避免 prepare 读到尚未提交的旧绑定并重建工作树。
    public void removeRepository(Long actor, Long projectId, Long repositoryId) {
        access.requireProjectAdmin(projectId, actor);
        var repository = repositories.selectOne(
            Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                .eq(ProjectRepositoryEntity::getProjectId, projectId)
                .eq(ProjectRepositoryEntity::getId, repositoryId));
        if (repository == null) return;
        Long providerId = repository.getProviderRepositoryId();
        locks.execute(projectId + "/repos/" + providerId, () -> {
            // 等锁期间原绑定可能已解绑并重新导入，不能按旧请求删除新工作树。
            var current = repositories.selectOne(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId)
                    .eq(ProjectRepositoryEntity::getId, repositoryId));
            if (current == null) return null;
            return sandboxSessions.withIdleProject(projectId, () -> {
                directories.deleteRepository(projectId, providerId);
                int deleted = repositories.delete(
                    Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                        .eq(ProjectRepositoryEntity::getProjectId, projectId)
                        .eq(ProjectRepositoryEntity::getId, repositoryId));
                if (deleted > 0) itemCache.evictProject(projectId);
                return deleted;
            });
        });
    }

    /**
     * 按 GitHub 仓库数字 ID 取得凭证；未导入、安装暂停或授权撤销时失败。
     */
    public String repositoryTokenByProviderId(
        Long actor, Long projectId, Long providerRepositoryId) {
        access.requireProjectMember(projectId, actor);
        var repository =
            repositories.selectOne(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId)
                    .eq(
                        ProjectRepositoryEntity::getProviderRepositoryId,
                        providerRepositoryId));
        return resolveToken(repository).token();
    }

    /**
     * git 通过 HTTP 访问 GitHub 的凭证环境；命令行里不出现 token。
     */
    public static Map<String, String> gitAuthEnvironment(String token) {
        String auth =
            Base64.getEncoder()
                .encodeToString(
                    ("x-access-token:" + token).getBytes(StandardCharsets.UTF_8));
        return Map.of(
            "GIT_CONFIG_COUNT",
            "1",
            "GIT_CONFIG_KEY_0",
            "http.https://github.com/.extraheader",
            "GIT_CONFIG_VALUE_0",
            "AUTHORIZATION: basic " + auth,
            "GIT_TERMINAL_PROMPT",
            "0");
    }

    /**
     * Agent 每次操作都检查当前项目访问权和导入关系，再取得仅授权目标仓库的凭证。
     */
    public RepositoryToken repositoryToken(Long actor, Long projectId, String fullName) {
        access.requireProjectMember(projectId, actor);
        var repository =
            repositories.selectOne(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId)
                    .eq(ProjectRepositoryEntity::getFullName, fullName));
        return resolveToken(repository);
    }

    RepositoryToken resolveToken(ProjectRepositoryEntity repository) {
        if (repository == null) throw notImported();
        var installation = installations.selectById(repository.getInstallationId());
        if (installation == null) throw installationNotFound();
        if (Boolean.TRUE.equals(installation.getSuspended())) throw suspended();
        return new RepositoryToken(
            app.installationToken(
                installation.getProviderInstallationId(),
                repository.getProviderRepositoryId()),
            repository.getProviderRepositoryId());
    }

    /**
     * 根据 Webhook 同步 App 安装状态和仓库授权。
     */
    @Transactional
    public void installationChanged(long providerId, boolean deleted) {
        var installation = installations.selectByProviderIdForUpdate(providerId);
        if (installation == null) return;
        if (deleted) {
            var imported = installationImports(installation.getId());
            installations.deleteById(installation.getId());
            evictImports(imported);
        } else {
            syncImports(installation);
        }
    }

    private void syncImports(GitHubInstallationEntity installation) {
        refresh(installation);
        var imported = installationImports(installation.getId());
        if (!Boolean.TRUE.equals(installation.getSuspended())) refreshImports(installation, imported);
        evictImports(imported);
    }

    private List<ProjectRepositoryEntity> installationImports(Long installationId) {
        return repositories.selectList(
            Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                .eq(ProjectRepositoryEntity::getInstallationId, installationId));
    }

    private void evictImports(List<ProjectRepositoryEntity> imported) {
        itemCache.evictProjects(imported.stream().map(ProjectRepositoryEntity::getProjectId)
            .collect(Collectors.toSet()));
    }

    private void refreshImports(GitHubInstallationEntity installation, List<ProjectRepositoryEntity> imports) {
        var remote = app.repositories(installation.getProviderInstallationId());
        for (var imported : imports) {
            var match =
                remote.stream()
                    .filter(r -> r.repositoryId() == imported.getProviderRepositoryId())
                    .findFirst();
            if (match.isEmpty()) repositories.deleteById(imported.getId());
            else {
                apply(imported, match.get());
                repositories.updateById(imported);
            }
        }
    }

    private void refreshConnection(GitHubInstallationEntity installation) {
        refresh(installation);
        evictImports(installationImports(installation.getId()));
    }

    private void refresh(GitHubInstallationEntity installation) {
        apply(installation, app.installation(installation.getProviderInstallationId()));
        installations.updateById(installation);
    }

    private void apply(GitHubInstallationEntity target, GitHubAppClient.Installation remote) {
        target.setAccountLogin(remote.accountLogin());
        target.setAccountType(remote.accountType());
        target.setSuspended(remote.suspended());
    }

    private void apply(ProjectRepositoryEntity target, GitHubAppClient.Repository remote) {
        target.setProviderRepositoryId(remote.repositoryId());
        target.setFullName(remote.fullName());
        target.setDefaultBranch(remote.defaultBranch());
        target.setHtmlUrl(remote.htmlUrl());
        target.setPrivateRepository(remote.privateRepository());
    }

    private GitHubInstallationEntity byProviderId(long id) {
        return installations.selectOne(
            Wrappers.<GitHubInstallationEntity>lambdaQuery()
                .eq(GitHubInstallationEntity::getProviderInstallationId, id));
    }

    private GitHubInstallationEntity requireUserInstallation(Long actor, Long id) {
        var installation = installations.selectByIdForUpdate(id);
        if (installation == null || !actor.equals(installation.getUserId())) throw installationNotFound();
        return installation;
    }

    private ApiException installationNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "GITHUB_INSTALLATION_NOT_FOUND", "GitHub App 安装不存在");
    }

    private ApiException invalid(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_GITHUB_ARGUMENT", message);
    }

    private ApiException notImported() {
        return new ApiException(HttpStatus.BAD_REQUEST, "REPOSITORY_NOT_IMPORTED", "请先将目标仓库导入当前项目");
    }

    private ApiException suspended() {
        return new ApiException(HttpStatus.CONFLICT, "INSTALLATION_SUSPENDED", "GitHub App 安装已暂停");
    }

    private LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    public record InstallationUrl(String installationUrl) {
    }

    public record AvailableRepository(
        Long installationId,
        long repositoryId,
        String fullName,
        String defaultBranch,
        String htmlUrl,
        boolean privateRepository) {
    }

    public record Catalog(String connectionStatus, List<CatalogRepository> items) {
    }

    public record RepositoryToken(String token, long providerRepositoryId) {
    }

    public record CatalogRepository(
        long providerRepositoryId,
        String fullName,
        String defaultBranch,
        String htmlUrl,
        boolean privateRepository,
        boolean imported) {
    }
}
