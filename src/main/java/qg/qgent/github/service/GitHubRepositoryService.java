package qg.qgent.github.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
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
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.workspace.service.WorkspaceOperationLock;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * 团队连接 App、项目导入仓库，以及 Agent 操作所需的安装凭证。
 */
@Service
@RequiredArgsConstructor
public class GitHubRepositoryService {
    public static final String FETCH_REFSPEC = "+refs/heads/*:refs/remotes/origin/*";

    private final GitHubInstallationMapper installations;
    private final GitHubInstallationStateMapper states;
    private final ProjectRepositoryMapper repositories;
    private final ProjectMapper projects;
    private final ProjectAccessService access;
    private final GitHubAppClient app;
    private final GitHubAppProperties properties;
    private final TokenService tokens;
    private final ProjectDirectoryService directories;
    private final WorkspaceOperationLock locks;
    private final BareRepositoryPreparer bareRepositories;

    /**
     * 安装回调地址由 GitHub App 设置里的 Setup URL 决定，代码无法覆盖。
     */
    @Transactional
    public InstallationUrl createInstallationUrl(Long actor, Long teamId, String client) {
        requireOwner(actor, teamId);
        app.requireConfigured();
        if (!List.of("WEB", "MOBILE").contains(client)) throw invalid("client 必须为 WEB 或 MOBILE");
        String raw = tokens.opaque();
        var state = new GitHubInstallationStateEntity();
        state.setActorId(actor);
        state.setTeamId(teamId);
        state.setStateHash(tokens.hash(raw));
        state.setClient(client);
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
        return new InstallationUrl(url, state.getExpiresAt());
    }

    @Transactional
    public CallbackResult callback(long providerId, String raw, String setupAction) {
        if (providerId <= 0) throw invalid("安装 ID 不合法");
        // GitHub 配置页更新回调不携带初始 state；只刷新已有连接，不建立新的团队归属。
        if ((raw == null || raw.isBlank()) && "update".equals(setupAction)) {
            var installation = byProviderId(providerId);
            if (installation == null) throw invalid("安装尚未连接团队，请从团队安装入口发起");
            refresh(installation);
            return new CallbackResult(installation.getTeamId(), "WEB");
        }
        if (raw == null || raw.isBlank() || raw.length() > 512) throw invalid("安装回调凭据无效");
        var state =
            states.selectOne(
                Wrappers.<GitHubInstallationStateEntity>lambdaQuery()
                    .eq(GitHubInstallationStateEntity::getStateHash, tokens.hash(raw))
                    .last("FOR UPDATE"));
        if (state == null || state.getUsedAt() != null || !state.getExpiresAt().isAfter(now()))
            throw invalid("安装回调已使用或过期，请重新发起安装");
        requireOwner(state.getActorId(), state.getTeamId());
        var installation = byProviderId(providerId);
        if (installation != null && !state.getTeamId().equals(installation.getTeamId()))
            throw new ApiException(
                HttpStatus.CONFLICT, "GITHUB_INSTALLATION_TEAM_CONFLICT", "此安装已连接其他团队");
        if (installation == null) {
            installation = new GitHubInstallationEntity();
            installation.setTeamId(state.getTeamId());
            installation.setProviderInstallationId(providerId);
            apply(installation, app.installation(providerId));
            try {
                installations.insert(installation);
            } catch (DuplicateKeyException e) {
                throw new ApiException(
                    HttpStatus.CONFLICT, "GITHUB_INSTALLATION_TEAM_CONFLICT", "此安装已连接团队");
            }
        } else refresh(installation);
        state.setUsedAt(now());
        states.updateById(state);
        return new CallbackResult(state.getTeamId(), state.getClient());
    }

    public List<GitHubInstallationEntity> listInstallations(Long actor, Long teamId) {
        access.requireTeamMember(teamId, actor);
        return installations.selectList(
            Wrappers.<GitHubInstallationEntity>lambdaQuery()
                .eq(GitHubInstallationEntity::getTeamId, teamId));
    }

    public List<AvailableRepository> listTeamRepositories(Long actor, Long teamId) {
        return listInstallations(actor, teamId).stream()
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
    public GitHubInstallationEntity sync(Long actor, Long teamId, Long installationId) {
        requireOwner(actor, teamId);
        var installation = requireInstallation(teamId, installationId);
        refresh(installation);
        if (!Boolean.TRUE.equals(installation.getSuspended())) refreshImports(installation);
        return installation;
    }

    /**
     * 解除本系统的团队连接并移除对应导入记录，不卸载 GitHub 账号上的 App。
     */
    public List<ProjectRepositoryEntity> listProjectRepositories(Long actor, Long projectId) {
        access.requireProjectMember(projectId, actor);
        return repositories.selectList(
            Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                .eq(ProjectRepositoryEntity::getProjectId, projectId));
    }

    /**
     * Agent 仅可列出当前项目已导入仓库，按 GitHub 仓库 ID 排序，不读取团队远端清单。
     */
    public Catalog catalog(Long actor, Long projectId) {
        access.requireProjectMember(projectId, actor);
        var project = projects.selectById(projectId);
        var teamInstallations =
            installations.selectList(
                Wrappers.<GitHubInstallationEntity>lambdaQuery()
                    .eq(GitHubInstallationEntity::getTeamId, project.getTeamId()));
        var imported =
            repositories.selectList(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId));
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
        return new Catalog(connectionStatus(teamInstallations), items);
    }

    private String connectionStatus(List<GitHubInstallationEntity> teamInstallations) {
        if (teamInstallations.isEmpty()) return "NOT_CONNECTED";
        long suspended =
            teamInstallations.stream()
                .filter(i -> Boolean.TRUE.equals(i.getSuspended()))
                .count();
        if (suspended == teamInstallations.size()) return "ALL_SUSPENDED";
        return suspended > 0 ? "PARTIALLY_SUSPENDED" : "ACTIVE";
    }

    // git 拉取最长持续到导入超时，不放在数据库事务里占着连接；失败时清理刚准备的 bare 仓。
    public ProjectRepositoryEntity importRepository(
        Long actor, Long projectId, Long installationId, long repositoryId) {
        access.requireProjectAdmin(projectId, actor);
        var installation =
            requireInstallation(projects.selectById(projectId).getTeamId(), installationId);
        if (Boolean.TRUE.equals(installation.getSuspended())) throw invalid("GitHub App 安装已暂停");
        var remote =
            app.repositories(installation.getProviderInstallationId()).stream()
                .filter(r -> r.repositoryId() == repositoryId)
                .findFirst()
                .orElseThrow(() -> invalid("仓库不在此安装的授权范围内"));
        return locks.execute(
            projectId + "/repos/" + repositoryId,
            () -> {
                var existing = findImported(projectId, repositoryId);
                if (existing != null) return existing;
                // 没有导入记录时目录只可能是上次失败留下的残留，先清掉避免影响本次准备。
                directories.deleteRepository(projectId, repositoryId);
                String token =
                    app.installationToken(installation.getProviderInstallationId(), repositoryId);
                bareRepositories.prepare(
                    projectId,
                    repositoryId,
                    remoteUrl(remote.fullName()),
                    token,
                    properties.getImportTimeout());
                var repository = new ProjectRepositoryEntity();
                repository.setProjectId(projectId);
                repository.setInstallationId(installationId);
                apply(repository, remote);
                try {
                    repositories.insert(repository);
                } catch (DuplicateKeyException e) {
                    throw new ApiException(
                        HttpStatus.CONFLICT, "REPOSITORY_ALREADY_IMPORTED", "仓库已导入，请刷新列表");
                } catch (RuntimeException exception) {
                    directories.deleteRepository(projectId, repositoryId);
                    throw exception;
                }
                return repository;
            });
    }

    public static String remoteUrl(String fullName) {
        return "https://github.com/" + fullName + ".git";
    }

    private ProjectRepositoryEntity findImported(Long projectId, long repositoryId) {
        return repositories.selectOne(
            Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                .eq(ProjectRepositoryEntity::getProjectId, projectId)
                .eq(ProjectRepositoryEntity::getProviderRepositoryId, repositoryId));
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
            directories.deleteRepository(projectId, providerId);
            repositories.delete(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId)
                    .eq(ProjectRepositoryEntity::getId, repositoryId));
            return null;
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
        if (repository == null) throw notImported();
        var installation =
            requireInstallation(
                projects.selectById(projectId).getTeamId(), repository.getInstallationId());
        if (Boolean.TRUE.equals(installation.getSuspended())) throw suspended();
        return app.installationToken(
            installation.getProviderInstallationId(), providerRepositoryId);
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
        var teamId = projects.selectById(projectId).getTeamId();
        var repository =
            repositories.selectOne(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(ProjectRepositoryEntity::getProjectId, projectId)
                    .eq(ProjectRepositoryEntity::getFullName, fullName));
        if (repository == null) throw notImported();
        var installation = requireInstallation(teamId, repository.getInstallationId());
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
        var installation = byProviderId(providerId);
        if (installation == null) return;
        if (deleted) installations.deleteById(installation.getId());
        else {
            refresh(installation);
            if (!Boolean.TRUE.equals(installation.getSuspended())) refreshImports(installation);
        }
    }

    private void refreshImports(GitHubInstallationEntity installation) {
        var remote = app.repositories(installation.getProviderInstallationId());
        for (var imported :
            repositories.selectList(
                Wrappers.<ProjectRepositoryEntity>lambdaQuery()
                    .eq(
                        ProjectRepositoryEntity::getInstallationId,
                        installation.getId()))) {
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

    private GitHubInstallationEntity requireInstallation(Long teamId, Long id) {
        var installation = installations.selectById(id);
        if (installation == null || !teamId.equals(installation.getTeamId()))
            throw new ApiException(
                HttpStatus.NOT_FOUND,
                "GITHUB_INSTALLATION_NOT_FOUND",
                "GitHub App 安装不存在或不属于团队");
        return installation;
    }

    private void requireOwner(Long actor, Long teamId) {
        access.requireTeamMember(teamId, actor);
        if (!access.isCanonicalTeamOwner(teamId, actor))
            throw new ApiException(HttpStatus.FORBIDDEN, "TEAM_OWNER_REQUIRED", "需要团队所有者权限");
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

    public record InstallationUrl(String installationUrl, LocalDateTime expiresAt) {
    }

    public record CallbackResult(Long teamId, String client) {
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
