package qg.qgent.sandbox.config;

import jakarta.annotation.PostConstruct;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/**
 * 沙箱容器的运行时、资源上限和回收配置。
 * 所有值均由部署环境控制，客户端请求不能放宽这些限制。
 */
@Data
@ConfigurationProperties(prefix = "sandbox")
public class SandboxProperties {

    // 容器运行时实现，可选值为 fake 或 docker。
    private String runtime = "docker";

    // 未发生操作时的默认存活时间。
    private Duration defaultIdleTtl = Duration.ofMinutes(30);

    // 沙箱允许的最大空闲存活时间。
    private Duration maxIdleTtl = Duration.ofHours(2);

    // 沙箱从创建开始计算的默认最大生命周期。
    private Duration defaultMaxLifetime = Duration.ofHours(4);

    // 沙箱生命周期的 Sandbox 本地硬上限。
    private Duration maxLifetime = Duration.ofHours(12);

    // 单次命令的默认执行超时时间。
    private Duration defaultExecutionTimeout = Duration.ofMinutes(15);

    // 单次命令执行超时的 Sandbox 本地硬上限。
    private Duration maxExecutionTimeout = Duration.ofHours(1);

    // 异步命令执行线程池大小。
    private int executionThreads = 4;

    // Docker Engine API 地址。
    private String dockerHost = "unix:///var/run/docker.sock";

    // 当前应用实例的稳定编号，用于容器恢复和执行归属。
    private String instanceId = "local";

    // 容器运行用户，格式 uid:gid，取值 0-2147483647（与 chown 使用的 int 一致）；
    // uid 和 gid 只接受 ASCII 十进制数字。0:0 以 root 运行，此时不调整工作区文件属主。
    private String containerUser = "10001:10001";

    // 工作区元数据目录，不挂载到沙箱。
    private String workspaceMetadataRoot = "/var/lib/qgents/workspace-metadata";

    // 镜像配置名称到实际镜像引用的映射。
    private Map<String, String> images = Map.of("dev-tools", "qgents/sandbox-dev-tools:0.2.0");

    // 单个沙箱可使用的内存字节数。
    private long memoryBytes = 4L * 1024 * 1024 * 1024;

    // Docker nanoCPUs 配置值，十亿表示一个 CPU 核心。
    private long nanoCpus = 2_000_000_000L;

    // 单个沙箱允许创建的最大进程数量。
    private long pidsLimit = 256L;

    // 网络策略：none 禁止网络，outbound 使用 Docker bridge 网络。
    private String networkPolicy = "outbound";

    // stdout 和 stderr 各自在 Sandbox 内存中允许保留的最大字节数。
    private int maxOutputBytes = 1024 * 1024;

    // 是否把包管理器缓存持久化到项目目录（caches/），跨沙箱复用；false 时回退为每个 Sandbox 独立 tmpfs。
    private boolean persistentCaches = true;

    // persistentCaches=false 时单个 Sandbox 的 Maven / Maven Wrapper 缓存容量上限（Docker tmpfs size）。
    private String mavenCacheSize = "2g";

    // persistentCaches=false 时单个 Sandbox 的 Gradle 缓存容量上限（Docker tmpfs size）。
    private String gradleCacheSize = "3g";

    // persistentCaches=false 时单个 Sandbox 的 npm 缓存容量上限（Docker tmpfs size）。
    private String npmCacheSize = "1g";

    // 沙箱开发用户 HOME 的临时可写容量，覆盖各构建工具的隐藏状态目录；始终随沙箱销毁。
    private String developerHomeSize = "8g";

    // 沙箱内 Git 的默认提交身份；通过系统级 gitconfig 注入，仓库本地、用户全局和显式 -c 配置优先。
    // 两项同时为空时关闭注入，避免覆盖部署环境自己的身份配置。
    private String gitIdentityName = "Qgents Agent";
    private String gitIdentityEmail = "agent@qgents.local";

    // 新建沙箱默认使用的镜像配置。
    private String imageProfile = "dev-tools";

    @PostConstruct
    void validateContainerUser() {
        String[] parts = containerUser == null ? new String[0] : containerUser.split(":", -1);
        if (parts.length != 2) {
            throw invalidContainerUser();
        }
        containerId(parts[0]);
        containerId(parts[1]);
    }

    @PostConstruct
    void validateGitIdentity() {
        if (hasText(gitIdentityName) != hasText(gitIdentityEmail)) {
            throw new IllegalArgumentException(
                "sandbox.git-identity-name 与 sandbox.git-identity-email 必须同时设置或同时为空");
        }
        rejectControlCharacters(gitIdentityName, "sandbox.git-identity-name");
        rejectControlCharacters(gitIdentityEmail, "sandbox.git-identity-email");
    }

    public boolean hasGitIdentity() {
        return hasText(gitIdentityName) && hasText(gitIdentityEmail);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void rejectControlCharacters(String value, String property) {
        if (value == null) return;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < 0x20 || character == 0x7f) {
                throw new IllegalArgumentException(property + " 不能包含控制字符");
            }
        }
    }

    public int containerUid() {
        return Integer.parseInt(containerUser.split(":")[0]);
    }

    public int containerGid() {
        return Integer.parseInt(containerUser.split(":")[1]);
    }

    public boolean runsAsRoot() {
        return containerUid() == 0 && containerGid() == 0;
    }

    private static int containerId(String value) {
        if (value == null
            || value.isEmpty()
            || value.length() > 10
            || !value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            throw invalidContainerUser();
        }
        long id = Long.parseLong(value);
        if (id > Integer.MAX_VALUE) {
            throw invalidContainerUser();
        }
        return (int) id;
    }

    private static IllegalArgumentException invalidContainerUser() {
        return new IllegalArgumentException(
            "sandbox.container-user 必须是 uid:gid 形式的非负整数，uid 和 gid 取值 0-2147483647");
    }
}
