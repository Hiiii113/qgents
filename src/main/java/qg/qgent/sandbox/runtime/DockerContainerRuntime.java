package qg.qgent.sandbox.runtime;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.HostConfig;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.exception.SandboxException;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.http.HttpStatus.CONFLICT;

/**
 * 通过 Docker Engine API 管理真实沙箱容器。
 * 容器元数据同时写入 Docker 标签，使 Sandbox 重启后可以重新认领仍在运行的容器。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "sandbox.runtime", havingValue = "docker")
public class DockerContainerRuntime implements ContainerRuntime {
    private static final String LABEL_PREFIX = "qgents.";
    private static final String MANAGED_LABEL = LABEL_PREFIX + "managed";
    private static final String INSTANCE_LABEL = LABEL_PREFIX + "instance-id";
    private static final String WARM_LABEL = LABEL_PREFIX + "warm";
    private static final String SANDBOX_LABEL = LABEL_PREFIX + "sandbox-id";
    private static final String AGENT_RUN_LABEL = LABEL_PREFIX + "agent-run-id";
    private static final String WORKSPACE_LABEL = LABEL_PREFIX + "workspace-storage-key";
    private static final String IMAGE_PROFILE_LABEL = LABEL_PREFIX + "image-profile";
    private static final String CREATED_AT_LABEL = LABEL_PREFIX + "created-at";
    private static final String LAST_ACTIVE_AT_LABEL = LABEL_PREFIX + "last-active-at";
    private static final String EXPIRES_AT_LABEL = LABEL_PREFIX + "expires-at";
    private static final String MAX_EXPIRES_AT_LABEL = LABEL_PREFIX + "max-expires-at";
    private static final String EXECUTION_TIMEOUT_LABEL =
        LABEL_PREFIX + "execution-timeout-seconds";

    private final DockerClient docker;
    private final SandboxProperties properties;
    private final WorkspacePathResolver paths;
    private final SandboxBindFactory bindFactory;
    private final ProjectDirectoryService projects;
    private final ConcurrentMap<UUID, SandboxAllocation> allocations = new ConcurrentHashMap<>();
    private final ConcurrentMap<Path, Object> gitConfigLocks = new ConcurrentHashMap<>();
    private final Object recoveryLock = new Object();
    private volatile boolean recoveryPending;

    /**
     * 创建一个非特权沙箱容器，并挂载 Workspace。
     * 外层按工作区串行化创建请求；不同工作区通过并发容器表互不阻塞。
     */
    @Override
    public SandboxAllocation create(SandboxAllocation allocation) {
        SandboxAllocation existing = allocations.get(allocation.getId());
        if (existing != null) {
            throw new SandboxException(CONFLICT, "SANDBOX_ID_CONFLICT", "沙箱编号已经存在");
        }

        String storageKey = allocation.getWorkspaceStorageKey();
        projects.skillsRoot(WorkspacePathResolver.projectId(storageKey));
        Path workspace = paths.resolveLocal(storageKey);
        Path projectRoot = workspace.getParent().getParent();
        Path cacheRoot = projects.cacheRoot(projectRoot);
        writeGitIdentity(cacheRoot);
        String image =
            Optional.ofNullable(properties.getImages().get(allocation.getImageProfile()))
                .orElseThrow(() ->
                    new SandboxException(
                        CONFLICT, "IMAGE_PROFILE_NOT_CONFIGURED", "镜像配置尚未映射到镜像"));
        HostConfig hostConfig =
            HostConfig.newHostConfig()
                .withBinds(bindFactory.create(allocation))
                .withReadonlyRootfs(false)
                .withInit(true)
                .withNetworkMode(networkMode())
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges:true"))
                .withMemory(properties.getMemoryBytes())
                .withNanoCPUs(properties.getNanoCpus())
                .withPidsLimit(properties.getPidsLimit())
                .withTmpFs(tmpfsMounts());

        String containerId = null;
        try {
            containerId =
                docker.createContainerCmd(image)
                    .withName("qgents-sandbox-" + allocation.getId())
                    .withUser(properties.getContainerUser())
                    .withWorkingDir("/workspace")
                    .withEnv(environment())
                    .withLabels(labels(allocation))
                    .withHostConfig(hostConfig)
                    .withCmd("sleep", "infinity")
                    .exec()
                    .getId();
            docker.startContainerCmd(containerId).exec();
            allocation.setRuntimeHandle(containerId);
            allocations.put(allocation.getId(), allocation);
            log.info(
                "sandbox container started sandboxId={} agentRunId={} workspace={} containerId={}",
                allocation.getId(),
                allocation.getAgentRunId(),
                allocation.getWorkspaceStorageKey(),
                containerId);
            return allocation;
        } catch (RuntimeException exception) {
            log.warn(
                "DOCKER_CREATE_FAILED sandboxId={} workspace={} category={}",
                allocation.getId(),
                allocation.getWorkspaceStorageKey(),
                exception.getClass().getSimpleName());
            removeContainerQuietly(containerId);
            throw new SandboxException(BAD_GATEWAY, "DOCKER_CREATE_FAILED", "Docker Engine 创建沙箱失败");
        }
    }

    /**
     * 将 Git 默认身份写入项目目录，作为系统级配置回退。
     * 只改 system scope，仓库本地、用户全局和显式 -c 配置仍然优先；关闭身份时不留下旧文件。
     */
    private void writeGitIdentity(Path cacheRoot) {
        Path config = cacheRoot.resolve(SandboxBindFactory.GIT_CONFIG_FILE);
        String content = gitIdentityConfig();
        Object lock =
            gitConfigLocks.computeIfAbsent(
                cacheRoot.toAbsolutePath().normalize(), ignored -> new Object());
        synchronized (lock) {
            try {
                if (content.isEmpty()) {
                    Files.deleteIfExists(config);
                    return;
                }
                if (Files.exists(config)
                    && Files.readString(config, StandardCharsets.UTF_8).equals(content)) {
                    return;
                }
                Path temporary = Files.createTempFile(cacheRoot, "gitconfig-", ".tmp");
                try {
                    Files.writeString(temporary, content, StandardCharsets.UTF_8);
                    try {
                        // 配置以只读方式挂载到沙箱，保留普通文件读取权限即可。
                        Files.setPosixFilePermissions(
                            temporary, PosixFilePermissions.fromString("rw-r--r--"));
                    } catch (UnsupportedOperationException e) {
                        // Windows 挂载不支持 POSIX 权限。
                    }
                    // 正在执行的 Git 命令不能读到空文件或写了一半的配置。
                    Files.move(
                        temporary,
                        config,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    Files.deleteIfExists(temporary);
                }
            } catch (IOException e) {
                throw new UncheckedIOException("沙箱 Git 身份配置写入失败", e);
            }
        }
    }

    private String gitIdentityConfig() {
        if (!properties.hasGitIdentity()) return "";
        // 默认身份写在前，再 include 原系统配置，让管理员已有的 system 级身份和配置保持优先。
        return "[user]\n\tname = %s\n\temail = %s\n[include]\n\tpath = /etc/gitconfig\n".formatted(
            quoted(properties.getGitIdentityName().trim()),
            quoted(properties.getGitIdentityEmail().trim()));
    }

    private static String quoted(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private List<String> environment() {
        if (!properties.hasGitIdentity()) return List.of();
        return List.of("GIT_CONFIG_SYSTEM=" + SandboxBindFactory.CONTAINER_GIT_CONFIG);
    }

    Map<String, String> tmpfsMounts() {
        return Map.of(
            "/tmp", "rw,noexec,nosuid,size=512m",
            "/var/tmp", "rw,noexec,nosuid,size=512m",
            "/run", "rw,noexec,nosuid,size=64m");
    }

    @Override
    public Optional<SandboxAllocation> find(UUID sandboxId) {
        return Optional.ofNullable(allocations.get(sandboxId));
    }

    @Override
    public List<SandboxAllocation> findAll() {
        // Both workspace acquisition and scheduled reclamation enumerate allocations here.
        if (recoveryPending) {
            synchronized (recoveryLock) {
                if (recoveryPending) recoverManagedContainers();
                if (recoveryPending) {
                    throw new SandboxException(BAD_GATEWAY, "DOCKER_RECOVERY_PENDING", "暂时无法恢复 Docker 沙箱");
                }
            }
        }
        return List.copyOf(allocations.values());
    }

    /**
     * 从 Docker daemon 全局查询所有 Sandbox 创建的运行中容器，避免只检查当前 JVM 内存。
     */
    @Override
    public boolean isWorkspaceInUse(String workspaceStorageKey) {
        return docker
            .listContainersCmd()
            .withShowAll(false)
            .withLabelFilter(
                Map.of(MANAGED_LABEL, "true", WORKSPACE_LABEL, workspaceStorageKey))
            .exec()
            .stream()
            .findAny()
            .isPresent();
    }

    @Override
    public boolean isRunning(SandboxAllocation allocation) {
        try {
            return Boolean.TRUE.equals(docker.inspectContainerCmd(allocation.getRuntimeHandle())
                .exec().getState().getRunning());
        } catch (NotFoundException alreadyRemoved) {
            return false;
        }
    }

    @Override
    public void stopProcesses(SandboxAllocation allocation) {
        DockerExecutionProcesses.stop(docker, allocation.getRuntimeHandle(), null);
    }

    @Override
    public void recordActivity(SandboxAllocation allocation, Instant lastActiveAt, Instant expiresAt) {
        // Docker labels are immutable. Store updates outside the sandbox alongside workspace locks.
        Path file = activityFile(allocation.getId());
        try {
            Files.createDirectories(file.getParent());
            Path temporary = Files.createTempFile(file.getParent(), "activity-", ".tmp");
            try {
                Files.writeString(temporary, lastActiveAt + "\n" + expiresAt + "\n");
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException exception) {
            throw new UncheckedIOException("沙箱活动时间写入失败", exception);
        }
    }

    private Path activityFile(UUID sandboxId) {
        return Path.of(properties.getWorkspaceMetadataRoot(), "sandbox-activity", sandboxId.toString());
    }

    private void removeActivity(UUID sandboxId) {
        try {
            Files.deleteIfExists(activityFile(sandboxId));
        } catch (IOException exception) {
            log.warn("沙箱活动记录清理失败 sandboxId={}", sandboxId, exception);
        }
    }

    /**
     * 销毁 Sandbox 容器。Workspace 独立于沙箱容器。
     * 外层按工作区串行化销毁请求；不同工作区互不阻塞。
     */
    @Override
    public void destroy(UUID sandboxId) {
        SandboxAllocation allocation = allocations.remove(sandboxId);
        if (allocation == null || allocation.getRuntimeHandle() == null) {
            return;
        }
        try {
            removeContainer(allocation.getRuntimeHandle());
            removeActivity(sandboxId);
            log.info(
                "sandbox container removed sandboxId={} agentRunId={} containerId={}",
                sandboxId,
                allocation.getAgentRunId(),
                allocation.getRuntimeHandle());
        } catch (RuntimeException exception) {
            allocations.putIfAbsent(sandboxId, allocation);
            throw new SandboxException(
                BAD_GATEWAY, "DOCKER_DESTROY_FAILED", "Docker Engine 销毁沙箱失败");
        }
    }

    /**
     * Sandbox 启动时重新认领带有受管标签且仍在运行的容器。
     * 标签不完整、已停止或已经过期的容器会被清理，避免形成无法管理的孤儿资源。
     */
    @PostConstruct
    void recoverManagedContainers() {
        List<Container> containers;
        try {
            containers =
                docker.listContainersCmd()
                    .withShowAll(true)
                    .withLabelFilter(
                        Map.of(
                            MANAGED_LABEL,
                            "true",
                            INSTANCE_LABEL,
                            properties.getInstanceId()))
                    .exec();
        } catch (RuntimeException exception) {
            // Keep chat available, but rescan before handing any workspace to a new writer.
            recoveryPending = true;
            log.warn("暂时无法扫描 Docker 受管容器", exception);
            return;
        }

        Instant now = Instant.now();
        for (Container container : containers) {
            recoverContainer(container, now);
        }
        recoveryPending = false;
    }

    private void recoverContainer(Container container, Instant now) {
        SandboxAllocation allocation;
        try {
            allocation = allocationFrom(container);
        } catch (IllegalArgumentException | DateTimeParseException | SandboxException | IOException exception) {
            log.warn("清理恢复信息无效的受管容器，containerId={}", container.getId());
            removeContainer(container.getId());
            return;
        }

        allocations.put(allocation.getId(), allocation);
        try {
            if (now.isBefore(allocation.getExpiresAt())
                && now.isBefore(allocation.getMaxExpiresAt()) && isRunning(allocation)) {
                stopProcesses(allocation);
                return;
            }
        } catch (RuntimeException exception) {
            log.warn("无法恢复受管容器，containerId={}", container.getId(), exception);
        }

        // Retain the allocation and activity record if Docker cannot remove the container yet.
        allocation.setStatus(SandboxAllocation.DRAIN_FAILED);
        try {
            destroy(allocation.getId());
        } catch (SandboxException exception) {
            log.warn("受管容器清理失败，将重试，containerId={}", container.getId(), exception);
        }
    }

    private SandboxAllocation allocationFrom(Container container) throws IOException {
        Map<String, String> labels = container.getLabels();
        if (!"true".equals(requiredLabel(labels, WARM_LABEL))) {
            throw new IllegalArgumentException("容器不支持温复用");
        }
        UUID sandboxId = UUID.fromString(requiredLabel(labels, SANDBOX_LABEL));
        Long agentRunId = optionalLongLabel(labels, AGENT_RUN_LABEL);
        Instant createdAt = Instant.parse(requiredLabel(labels, CREATED_AT_LABEL));
        Instant maxExpiresAt = Instant.parse(requiredLabel(labels, MAX_EXPIRES_AT_LABEL));
        Instant lastActiveAt = Instant.parse(requiredLabel(labels, LAST_ACTIVE_AT_LABEL));
        Instant expiresAt = Instant.parse(requiredLabel(labels, EXPIRES_AT_LABEL));
        String storageKey = requiredLabel(labels, WORKSPACE_LABEL);
        WorkspacePathResolver.workspaceId(storageKey);
        Duration executionTimeout = Duration.ofSeconds(Long.parseLong(requiredLabel(labels, EXECUTION_TIMEOUT_LABEL)));
        if (executionTimeout.isNegative() || executionTimeout.isZero()) {
            throw new IllegalArgumentException("无效的沙箱命令超时");
        }
        validateActivity(createdAt, lastActiveAt, expiresAt, maxExpiresAt);
        Path activity = activityFile(sandboxId);
        if (Files.exists(activity)) {
            List<String> times = Files.readAllLines(activity);
            if (times.size() != 2) throw new IllegalArgumentException("无效的沙箱活动记录");
            Instant recordedActivity = Instant.parse(times.get(0));
            Instant recordedExpiry = Instant.parse(times.get(1));
            validateActivity(lastActiveAt, recordedActivity, recordedExpiry, maxExpiresAt);
            lastActiveAt = recordedActivity;
            expiresAt = recordedExpiry;
        }
        return new SandboxAllocation(
            sandboxId,
            agentRunId,
            storageKey,
            requiredLabel(labels, IMAGE_PROFILE_LABEL),
            "READY",
            "DOCKER",
            createdAt,
            lastActiveAt,
            expiresAt,
            maxExpiresAt,
            executionTimeout,
            container.getId());
    }

    private static void validateActivity(Instant earliestActivity, Instant lastActiveAt,
                                         Instant expiresAt, Instant maxExpiresAt) {
        if (lastActiveAt.isBefore(earliestActivity) || expiresAt.isBefore(lastActiveAt)
            || expiresAt.isAfter(maxExpiresAt)) {
            throw new IllegalArgumentException("无效的沙箱活动时间");
        }
    }

    private Map<String, String> labels(SandboxAllocation allocation) {
        Map<String, String> labels = new HashMap<>();
        labels.put(MANAGED_LABEL, "true");
        labels.put(INSTANCE_LABEL, properties.getInstanceId());
        labels.put(WARM_LABEL, "true");
        labels.put(SANDBOX_LABEL, allocation.getId().toString());
        if (allocation.getAgentRunId() != null) {
            labels.put(AGENT_RUN_LABEL, allocation.getAgentRunId().toString());
        }
        labels.put(WORKSPACE_LABEL, allocation.getWorkspaceStorageKey());
        labels.put(IMAGE_PROFILE_LABEL, allocation.getImageProfile());
        labels.put(CREATED_AT_LABEL, allocation.getCreatedAt().toString());
        labels.put(LAST_ACTIVE_AT_LABEL, allocation.getLastActiveAt().toString());
        labels.put(EXPIRES_AT_LABEL, allocation.getExpiresAt().toString());
        labels.put(MAX_EXPIRES_AT_LABEL, allocation.getMaxExpiresAt().toString());
        labels.put(
            EXECUTION_TIMEOUT_LABEL,
            Long.toString(allocation.getExecutionTimeout().toSeconds()));
        return labels;
    }

    private String requiredLabel(Map<String, String> labels, String name) {
        String value = labels == null ? null : labels.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("容器缺少恢复标签：" + name);
        }
        return value;
    }

    private Long optionalLongLabel(Map<String, String> labels, String name) {
        String value = labels == null ? null : labels.get(name);
        return value == null || value.isBlank() ? null : Long.valueOf(value);
    }

    private void removeContainerQuietly(String containerId) {
        if (containerId == null) {
            return;
        }
        try {
            removeContainer(containerId);
        } catch (RuntimeException exception) {
            log.warn("清理 Docker 容器失败，containerId={}", containerId);
        }
    }

    private void removeContainer(String containerId) {
        try {
            docker.removeContainerCmd(containerId).withForce(true).withRemoveVolumes(true).exec();
        } catch (NotFoundException alreadyRemoved) {
            // An externally removed container needs no further cleanup.
        }
    }

    private String networkMode() {
        return switch (properties.getNetworkPolicy()) {
            case "none" -> "none";
            case "outbound" -> "bridge";
            default -> throw new SandboxException(
                CONFLICT, "NETWORK_POLICY_INVALID", "Sandbox 网络策略配置不合法");
        };
    }
}
