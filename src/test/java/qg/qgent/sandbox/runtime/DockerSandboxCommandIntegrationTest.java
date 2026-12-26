package qg.qgent.sandbox.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import qg.qgent.harness.tool.ToolOutput;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.execution.handler.CommandRunTool;
import qg.qgent.sandbox.execution.service.CommandExecutionService;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.sandbox.metrics.SandboxMetrics;
import qg.qgent.sandbox.service.SandboxCommands;
import qg.qgent.sandbox.service.SandboxService;
import qg.qgent.sandbox.service.SandboxSessionManager;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;
import qg.qgent.workspace.service.WorkSession;
import qg.qgent.workspace.tool.WorkspaceTools;

/**
 * End-to-end verification against a real local Docker sandbox container ({@code qgents/sandbox-dev-tools:0.2.0}).
 * Automatically skips when Docker or the sandbox image is unavailable (e.g., headless CI).
 */
class DockerSandboxCommandIntegrationTest {
    private static final String DEFAULT_IMAGE = "qgents/sandbox-dev-tools:0.2.0";
    private static final Pattern FULL_LOG_PATH = Pattern.compile("Full log: (/tmp/qgents-cmd-[0-9a-f-]+\\.log)");

    private static String dockerHost;
    private static String sandboxImage;

    @TempDir Path root;
    private DockerClient docker;
    private ExecutorService workers;
    private final List<Runnable> cleanups = new ArrayList<>();

    @BeforeAll
    static void checkDockerAvailability() throws IOException {
        String configuredHost = System.getenv("DOCKER_HOST");
        if (configuredHost != null && !configuredHost.isBlank()) {
            dockerHost = configuredHost.strip();
        } else {
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            dockerHost = windows ? "npipe:////./pipe/docker_engine" : "unix:///var/run/docker.sock";
        }
        String configuredImage = System.getenv("SANDBOX_DEV_TOOLS_IMAGE");
        sandboxImage = (configuredImage == null || configuredImage.isBlank()) ? DEFAULT_IMAGE : configuredImage.strip();

        try (DockerClient probe = createDockerClient(dockerHost)) {
            probe.pingCmd().exec();
            probe.inspectImageCmd(sandboxImage).exec();
        } catch (RuntimeException unavailable) {
            // docker-java wraps transport IO failures in a plain RuntimeException.
            if (!(unavailable instanceof NotFoundException) && !(unavailable.getCause() instanceof IOException)) {
                throw unavailable;
            }
            Assumptions.assumeTrue(
                false,
                "Docker or sandbox image " + sandboxImage + " unavailable: " + unavailable.getMessage());
        }
    }

    @BeforeEach
    void setUp() {
        docker = createDockerClient(dockerHost);
        workers = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() throws Exception {
        for (int i = cleanups.size() - 1; i >= 0; i--) {
            cleanups.get(i).run();
        }
        cleanups.clear();
        if (workers != null) {
            workers.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (docker != null) {
            docker.close();
        }
    }

    @Test
    void dualStreamsMultibyteAndNonZeroExitWorkInRealSandbox() throws Exception {
        Harness harness = startHarness(null);

        ToolOutput dual =
            harness.tools().runCommand(
                List.of(
                    "python3",
                    "-c",
                    "import sys; sys.stdout.write('标准输出: 你好 🚀\\n'); "
                        + "sys.stderr.write('错误输出: 警告 ⚠️\\n'); sys.exit(7)"),
                null,
                30);

        assertThat(dual.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(dual.errorCode()).isNull();
        assertThat(dual.text())
            .contains("Exit code: 7")
            .contains("stdout:\n标准输出: 你好 🚀")
            .contains("stderr:\n错误输出: 警告 ⚠️")
            .doesNotContain("/tmp/qgents-cmd-");

        ToolOutput stdoutOnly =
            harness.tools().runCommand(List.of("python3", "-c", "print('clean stdout')"), null, 30);
        assertThat(stdoutOnly.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(stdoutOnly.text())
            .contains("Exit code: 0")
            .contains("stdout:\nclean stdout")
            .doesNotContain("stderr:");
    }

    @Test
    void truncatedMultibyteLogIsSavedInSandboxTmpAndSearchableFromStartWithRg() throws Exception {
        Harness harness = startHarness(null);

        String script =
            "import sys\n"
                + "sys.stdout.write('EARLY_STDOUT_MARKER_42: 中文开头 🚀\\n')\n"
                + "for i in range(1, 2200):\n"
                + "    sys.stdout.write(f'line-{i:04d}: 日志内容测试数据_汉汉😀_{i}\\n')\n"
                + "sys.stdout.write('FINAL_STDOUT_MARKER_99: 中文结尾 ✅\\n')\n"
                + "sys.stderr.write('EARLY_STDERR_MARKER_77: 早期告警\\n')\n"
                + "for i in range(1, 150):\n"
                + "    sys.stderr.write(f'err-{i:03d}: stderr detail line\\n')\n"
                + "sys.stderr.write('FINAL_STDERR_MARKER_88: 最终错误\\n')\n";

        ToolOutput truncated =
            harness.tools().runCommand(List.of("python3", "-c", script), null, 60);

        assertThat(truncated.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(truncated.text())
            .contains("Exit code: 0")
            .contains("FINAL_STDOUT_MARKER_99: 中文结尾 ✅")
            .contains("FINAL_STDERR_MARKER_88: 最终错误")
            .doesNotContain("EARLY_STDOUT_MARKER_42")
            .doesNotContain("\uFFFD")
            .doesNotContain(root.toString())
            .contains("searchable with rg");

        Matcher matcher = FULL_LOG_PATH.matcher(truncated.text());
        assertThat(matcher.find()).as("Expected /tmp log path in: %s", truncated.text()).isTrue();
        String containerLogPath = matcher.group(1);

        // Use rg directly inside the SAME sandbox container to recover early stdout & stderr lines.
        ToolOutput rgStdout =
            harness.tools().runCommand(
                List.of("rg", "-n", "EARLY_STDOUT_MARKER_42", containerLogPath), null, 30);
        assertThat(rgStdout.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(rgStdout.text())
            .contains("Exit code: 0")
            .contains("EARLY_STDOUT_MARKER_42: 中文开头 🚀");

        ToolOutput rgStderr =
            harness.tools().runCommand(
                List.of("rg", "-n", "EARLY_STDERR_MARKER_77", containerLogPath), null, 30);
        assertThat(rgStderr.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(rgStderr.text())
            .contains("Exit code: 0")
            .contains("EARLY_STDERR_MARKER_77: 早期告警");
    }

    @Test
    void credentialedCommandRedactsSecretsAndNeverCreatesTempLogInSandbox() throws Exception {
        Harness harness = startHarness(null);
        String secret = "ghs_RealSandboxSecretToken9876543210";

        String script =
            "import os, sys\n"
                + "tok = os.environ['SECRET_TOKEN']\n"
                + "for i in range(2500):\n"
                + "    sys.stdout.write(f'row-{i:04d} auth={tok} padding-payload-0123456789\\n')\n"
                + "sys.stderr.write(f'fatal auth={tok}\\n')\n";

        ToolOutput output =
            harness.commands().run(
                harness.workspaceId(),
                ".",
                List.of("python3", "-c", script),
                Map.of("SECRET_TOKEN", secret));

        assertThat(output.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(output.text())
            .contains("[redacted]")
            .contains("row-2499")
            .contains("fatal auth=[redacted]")
            .doesNotContain(secret)
            .doesNotContain("/tmp/qgents-cmd-")
            .contains("credentialed commands");

        Path spool = harness.localWorkspace().getParent().resolve(".qgents-output")
            .resolve(harness.localWorkspace().getFileName());
        try (var directories = Files.list(spool)) {
            var outputDirectories = directories.toList();
            assertThat(outputDirectories).hasSize(1);
            Path hostOutputDir = outputDirectories.getFirst();
            assertThat(Files.readString(hostOutputDir.resolve("stdout"))).doesNotContain(secret);
            assertThat(Files.readString(hostOutputDir.resolve("stderr"))).doesNotContain(secret);
        }

        // Verify NO temp log file was written into container /tmp for the credentialed execution.
        ToolOutput lsTmp = harness.tools().runCommand(List.of("ls", "-A", "/tmp"), null, 30);
        assertThat(lsTmp.text()).contains("Exit code: 0").doesNotContain("qgents-cmd-");
    }

    @Test
    void tmpfsSpaceFullFailsGracefullyWithoutReturningNonexistentPath() throws Exception {
        Harness harness = startHarness("rw,noexec,nosuid,size=64k");

        String script =
            "import sys\n"
                + "sys.stdout.write('EARLY_ENOSPC_MARKER\\n')\n"
                + "for i in range(4000):\n"
                + "    sys.stdout.write(f'line-{i:04d}: ' + 'x' * 70 + '\\n')\n"
                + "sys.stdout.write('TAIL_AFTER_ENOSPC\\n')\n";

        ToolOutput output = harness.tools().runCommand(List.of("python3", "-c", script), null, 60);

        assertThat(output.status()).isEqualTo(ToolOutput.Status.OK);
        assertThat(output.text())
            .contains("Exit code: 0")
            .contains("TAIL_AFTER_ENOSPC")
            .doesNotContain("EARLY_ENOSPC_MARKER")
            .contains("Failed to save full log to sandbox /tmp; only this tail is available.")
            .doesNotContain("/tmp/qgents-cmd-");

    }

    @Test
    void timeoutKeepsSearchablePartialLog() throws Exception {
        Harness harness = startHarness(null);
        ToolOutput output = harness.tools().runCommand(
            List.of("sh", "-c", "echo EARLY_TIMEOUT; seq 1 30000; echo LAST_LINE; sleep 30"), null, 2);

        assertThat(output.errorCode()).isEqualTo("TOOL_EXECUTION_TIMED_OUT");
        assertThat(output.text()).contains("LAST_LINE").doesNotContain("EARLY_TIMEOUT");
        Matcher matcher = FULL_LOG_PATH.matcher(output.text());
        assertThat(matcher.find()).isTrue();
        ToolOutput recovered = harness.tools().runCommand(
            List.of("rg", "EARLY_TIMEOUT", matcher.group(1)), null, 30);
        assertThat(recovered.text()).contains("Exit code: 0", "EARLY_TIMEOUT");
    }

    private Harness startHarness(String tmpMountOverride) throws Exception {
        Long projectId = TestIds.next();
        Long workspaceId = TestIds.next();
        String storageKey = projectId + "/workspaces/" + workspaceId;
        var directories = new ProjectDirectoryService(root.toString(), root.toString());
        var paths = new WorkspacePathResolver(directories);
        Path localWorkspace = paths.resolveLocal(storageKey);
        Files.createDirectories(localWorkspace);
        Files.createDirectories(paths.resolveLocalGit(storageKey));

        SandboxProperties properties = new SandboxProperties();
        properties.setDockerHost(dockerHost);
        properties.setImages(Map.of("dev-tools", sandboxImage));
        properties.setImageProfile("dev-tools");
        properties.setPersistentCaches(false);
        properties.setNetworkPolicy("none");
        String hostUser = hostContainerUser();
        if (hostUser != null) properties.setContainerUser(hostUser);

        DockerContainerRuntime runtime =
            tmpMountOverride == null
                ? new DockerContainerRuntime(
                    docker,
                    properties,
                    paths,
                    new SandboxBindFactory(paths, properties),
                    directories)
                : new DockerContainerRuntime(
                    docker,
                    properties,
                    paths,
                    new SandboxBindFactory(paths, properties),
                    directories) {
                    @Override
                    Map<String, String> tmpfsMounts() {
                        Map<String, String> mounts = new LinkedHashMap<>(super.tmpfsMounts());
                        mounts.put("/tmp", tmpMountOverride);
                        return Map.copyOf(mounts);
                    }
                };

        UUID sandboxId = UUID.randomUUID();
        Instant now = Instant.now();
        SandboxAllocation allocation =
            new SandboxAllocation(
                sandboxId,
                TestIds.next(),
                storageKey,
                "dev-tools",
                "READY",
                "DOCKER",
                now,
                now,
                now.plusSeconds(600),
                now.plusSeconds(3600),
                Duration.ofSeconds(120),
                null);
        runtime.create(allocation);
        cleanups.add(() -> runtime.destroy(sandboxId));

        DockerCommandExecutor executor = new DockerCommandExecutor(docker, properties);
        SandboxService sandboxes = mock(SandboxService.class);
        when(sandboxes.findAllocation(sandboxId)).thenReturn(allocation);
        when(sandboxes.create(any(), any(), anyString(), any())).thenReturn(allocation);

        CommandExecutionService executionService =
            new CommandExecutionService(
                sandboxes,
                paths,
                new CommandRunTool(executor),
                properties,
                workers,
                SandboxMetrics.noop());

        WorkspaceMapper workspaceMapper = mock(WorkspaceMapper.class);
        WorkspaceEntity entity = new WorkspaceEntity();
        entity.setId(workspaceId);
        entity.setProjectId(projectId);
        when(workspaceMapper.selectById(workspaceId)).thenReturn(entity);

        SandboxSessionManager sessions =
            new SandboxSessionManager(sandboxes, directories, executionService, properties, workspaceMapper);
        SandboxCommands commands = new SandboxCommands(sessions, executionService);
        WorkSession session =
            new WorkSession() {
                @Override
                public Long workspaceId() {
                    return workspaceId;
                }

                @Override
                public Long readableWorkspaceId() {
                    return workspaceId;
                }

                @Override
                public Long ensure() {
                    return ensure(workspaceId);
                }

                @Override
                public Long ensure(Long id) {
                    return sessions.acquire(1L, projectId, id).workspaceId();
                }

                @Override
                public Long ensureLease() {
                    sessions.acquireLease(1L, projectId, workspaceId);
                    return workspaceId;
                }

                @Override
                public void select(Long id) {
                    throw new UnsupportedOperationException();
                }
            };
        session.ensure();
        WorkspaceTools tools = new WorkspaceTools(1L, projectId, workspaceId, null, null, commands, session);
        return new Harness(workspaceId, localWorkspace, commands, tools);
    }

    private record Harness(
        Long workspaceId,
        Path localWorkspace,
        SandboxCommands commands,
        WorkspaceTools tools) {
    }

    private static DockerClient createDockerClient(String host) {
        var config = DefaultDockerClientConfig.createDefaultConfigBuilder().withDockerHost(host).build();
        var transport =
            new ApacheDockerHttpClient.Builder()
                .dockerHost(URI.create(host))
                .sslConfig(config.getSSLConfig())
                .connectionTimeout(Duration.ofSeconds(10))
                .responseTimeout(Duration.ofSeconds(60))
                .build();
        return DockerClientImpl.getInstance(config, transport);
    }

    private String hostContainerUser() throws IOException {
        if (Files.getFileAttributeView(root, PosixFileAttributeView.class) == null) return null;
        Object uid = Files.getAttribute(root, "unix:uid");
        Object gid = Files.getAttribute(root, "unix:gid");
        return uid + ":" + gid;
    }
}
