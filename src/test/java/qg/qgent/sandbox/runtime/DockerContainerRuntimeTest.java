package qg.qgent.sandbox.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.HostConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.sandbox.config.SandboxProperties;
import qg.qgent.sandbox.filesystem.service.WorkspacePathResolver;
import qg.qgent.support.TestIds;

class DockerContainerRuntimeTest {
    @TempDir Path root;

    @Test
    void unavailableDockerDoesNotPreventApplicationStartup() {
        DockerClient docker = mock(DockerClient.class);
        when(docker.listContainersCmd()).thenThrow(new IllegalStateException("Docker unavailable"));
        var runtime =
                new DockerContainerRuntime(
                        docker,
                        new SandboxProperties(),
                        mock(WorkspacePathResolver.class),
                        mock(SandboxBindFactory.class),
                        mock(ProjectDirectoryService.class));

        org.junit.jupiter.api.Assertions.assertDoesNotThrow(runtime::recoverManagedContainers);
    }

    @Test
    void tmpfsMountsOnlyHoldScratchDirectoriesWhenCachesPersist() {
        Map<String, String> tmpfs = createdHostConfig(new SandboxProperties()).getTmpFs();

        assertEquals(4, tmpfs.size());
        assertEquals("rw,noexec,nosuid,size=512m", tmpfs.get("/tmp"));
        assertEquals("rw,noexec,nosuid,size=512m", tmpfs.get("/var/tmp"));
        assertEquals("rw,noexec,nosuid,size=64m", tmpfs.get("/run"));
        assertEquals(
                "rw,nosuid,nodev,uid=10001,gid=10001,mode=700,size=8g",
                tmpfs.get("/home/developer"));
    }

    @Test
    void tmpfsMountsUseConfiguredCacheSizesWhenPersistenceDisabled() {
        SandboxProperties properties = new SandboxProperties();
        properties.setPersistentCaches(false);
        properties.setMavenCacheSize("1g");
        properties.setGradleCacheSize("3g");
        properties.setNpmCacheSize("512m");
        Map<String, String> tmpfs = createdHostConfig(properties).getTmpFs();

        assertEquals(9, tmpfs.size());
        assertEquals(
                "rw,exec,nosuid,nodev,uid=10001,gid=10001,mode=700,size=1g",
                tmpfs.get("/home/developer/.m2"));
        assertEquals(
                "rw,exec,nosuid,nodev,uid=10001,gid=10001,mode=700,size=3g",
                tmpfs.get("/home/developer/.gradle"));
        assertEquals(
                "rw,nosuid,nodev,uid=10001,gid=10001,mode=700,size=512m",
                tmpfs.get("/home/developer/.npm"));
        assertEquals(
                "rw,exec,nosuid,nodev,uid=10001,gid=10001,mode=700,size=512m",
                tmpfs.get("/home/developer/.cache"));
        assertEquals(
                "rw,exec,nosuid,nodev,uid=10001,gid=10001,mode=700,size=1g",
                tmpfs.get("/opt/pnpm"));
    }

    @Test
    void tmpfsMountsUseConfiguredContainerUser() {
        SandboxProperties properties = new SandboxProperties();
        properties.setPersistentCaches(false);
        properties.setContainerUser("2000:3000");

        Map<String, String> tmpfs = createdHostConfig(properties).getTmpFs();

        assertEquals(
                "rw,nosuid,nodev,uid=2000,gid=3000,mode=700,size=8g",
                tmpfs.get("/home/developer"));
        assertEquals(
                "rw,exec,nosuid,nodev,uid=2000,gid=3000,mode=700,size=2g",
                tmpfs.get("/home/developer/.m2"));
        assertEquals(
                "rw,nosuid,nodev,uid=2000,gid=3000,mode=700,size=1g",
                tmpfs.get("/home/developer/.npm"));
        assertEquals("rw,noexec,nosuid,size=512m", tmpfs.get("/tmp"));
    }

    @Test
    void createUsesConfiguredRootUser() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        String storageKey = projectId + "/workspaces/11";
        SandboxProperties properties = new SandboxProperties();
        properties.setContainerUser("0:0");
        var directories =
                new ProjectDirectoryService(
                        localRoot.toString(), root.resolve("host").toString());
        DockerClient docker = mock(DockerClient.class);
        CreateContainerCmd createCmd = stubContainerCreation(docker);
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);

        new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories)
                .create(allocation(storageKey));

        verify(createCmd).withUser("0:0");
        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfigCaptor.capture());
        assertEquals(
                "rw,nosuid,nodev,uid=0,gid=0,mode=700,size=8g",
                hostConfigCaptor.getValue().getTmpFs().get("/home/developer"));
        assertThat(localRoot.resolve(projectId + "/caches/m2")).isDirectory();
    }

    @Test
    void createMountsPersistentCachesAndFallbackGitIdentity() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        String storageKey = projectId + "/workspaces/11";
        Files.createDirectories(localRoot.resolve(projectId + "/workspaces/11"));
        SandboxProperties properties = new SandboxProperties();
        var directories =
                new ProjectDirectoryService(
                        localRoot.toString(), root.resolve("host").toString());

        DockerClient docker = mock(DockerClient.class);
        CreateContainerCmd createCmd = stubContainerCreation(docker);

        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        DockerContainerRuntime runtime =
                new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories);

        SandboxAllocation allocation = allocation(storageKey);
        runtime.create(allocation);

        verify(createCmd).withUser("10001:10001");
        ArgumentCaptor<Map<String, String>> labelsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(createCmd).withLabels(labelsCaptor.capture());
        assertEquals(
                allocation.getAgentRunId().toString(),
                labelsCaptor.getValue().get("qgents.agent-run-id"));
        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfigCaptor.capture());
        HostConfig hostConfig = hostConfigCaptor.getValue();
        assertFalse(hostConfig.getReadonlyRootfs());
        assertEquals(properties.getMemoryBytes(), hostConfig.getMemory());
        assertEquals(properties.getNanoCpus(), hostConfig.getNanoCPUs());
        assertEquals(properties.getPidsLimit(), hostConfig.getPidsLimit());
        assertEquals(
                "rw,nosuid,nodev,uid=10001,gid=10001,mode=700,size=8g",
                hostConfig.getTmpFs().get("/home/developer"));
        assertEquals("rw,noexec,nosuid,size=512m", hostConfig.getTmpFs().get("/var/tmp"));
        assertFalse(hostConfig.getTmpFs().containsKey("/home/developer/.m2"));

        Path hostProject = root.resolve("host").resolve(projectId.toString());
        List<Bind> binds = Arrays.asList(hostConfig.getBinds());
        assertEquals(
                List.of(
                        "/qgents/project/.git",
                        "/qgents/project/workspaces/11",
                        "/workspace",
                        "/home/developer/.m2",
                        "/home/developer/.gradle",
                        "/home/developer/.npm",
                        "/home/developer/.cache",
                        "/opt/pnpm",
                        "/qgents/gitconfig"),
                binds.stream().map(bind -> bind.getVolume().getPath()).toList());
        assertEquals(
                List.of(
                        hostProject.resolve(".git").toString(),
                        hostProject.resolve("workspaces/11").toString(),
                        hostProject.resolve("workspaces/11").toString(),
                        hostProject.resolve("caches/m2").toString(),
                        hostProject.resolve("caches/gradle").toString(),
                        hostProject.resolve("caches/npm").toString(),
                        hostProject.resolve("caches/cache").toString(),
                        hostProject.resolve("caches/pnpm").toString(),
                        hostProject.resolve("caches/gitconfig").toString()),
                binds.stream().map(Bind::getPath).toList());
        binds.subList(0, 8).forEach(bind -> assertEquals(AccessMode.rw, bind.getAccessMode()));
        assertEquals(AccessMode.ro, binds.get(8).getAccessMode());

        Path localCaches = localRoot.resolve(projectId + "/caches");
        for (String directory : List.of("m2", "gradle", "npm", "cache", "pnpm")) {
            assertThat(localCaches.resolve(directory)).isDirectory();
        }
        assertEquals(
                "[user]\n"
                        + "\tname = \"Qgents Agent\"\n"
                        + "\temail = \"agent@qgents.local\"\n"
                        + "[include]\n"
                        + "\tpath = /etc/gitconfig\n",
                Files.readString(localCaches.resolve("gitconfig"), StandardCharsets.UTF_8));

        ArgumentCaptor<List<String>> environmentCaptor = ArgumentCaptor.forClass(List.class);
        verify(createCmd).withEnv(environmentCaptor.capture());
        assertEquals(
                List.of("GIT_CONFIG_SYSTEM=/qgents/gitconfig"),
                environmentCaptor.getValue());
    }

    @Test
    void createDoesNotChangeExistingWorkspaceOwnership() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        String storageKey = projectId + "/workspaces/11";
        Path workspace = Files.createDirectories(localRoot.resolve(storageKey));
        Path file = workspace.resolve("owned.txt");
        Files.writeString(file, "content", StandardCharsets.UTF_8);
        Assumptions.assumeTrue(
                Files.getFileAttributeView(file, PosixFileAttributeView.class) != null);
        Object uidBefore = Files.getAttribute(file, "unix:uid");
        Object gidBefore = Files.getAttribute(file, "unix:gid");
        SandboxProperties properties = new SandboxProperties();
        properties.setContainerUser("1234:5678");
        var directories =
                new ProjectDirectoryService(
                        localRoot.toString(), root.resolve("host").toString());
        DockerClient docker = mock(DockerClient.class);
        stubContainerCreation(docker);
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);

        new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories)
                .create(allocation(storageKey));

        assertEquals(uidBefore, Files.getAttribute(file, "unix:uid"));
        assertEquals(gidBefore, Files.getAttribute(file, "unix:gid"));
    }

    @Test
    void createsDifferentWorkspacesWithoutGlobalLock() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        var directories =
                new ProjectDirectoryService(
                        localRoot.toString(), root.resolve("host").toString());
        SandboxProperties properties = new SandboxProperties();
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        DockerClient docker = mock(DockerClient.class);
        AtomicInteger containerSequence = new AtomicInteger();
        when(docker.createContainerCmd(anyString()))
                .thenAnswer(
                        ignored ->
                                createCommand(
                                        "container-" + containerSequence.incrementAndGet()));
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        when(docker.startContainerCmd("container-1"))
                .thenAnswer(
                        ignored -> {
                            StartContainerCmd command = mock(StartContainerCmd.class);
                            doAnswer(
                                            invocation -> {
                                                firstStarted.countDown();
                                                releaseFirst.await(5, TimeUnit.SECONDS);
                                                return null;
                                            })
                                    .when(command)
                                    .exec();
                            return command;
                        });
        when(docker.startContainerCmd("container-2"))
                .thenAnswer(ignored -> mock(StartContainerCmd.class));
        DockerContainerRuntime runtime =
                new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories);
        SandboxAllocation first = allocation(projectId + "/workspaces/1");
        SandboxAllocation second = allocation(projectId + "/workspaces/2");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<SandboxAllocation> firstCreation =
                    executor.submit(() -> runtime.create(first));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

            Future<SandboxAllocation> secondCreation =
                    executor.submit(() -> runtime.create(second));
            assertEquals(
                    "container-2",
                    secondCreation.get(2, TimeUnit.SECONDS).getRuntimeHandle());

            releaseFirst.countDown();
            assertEquals(
                    "container-1",
                    firstCreation.get(5, TimeUnit.SECONDS).getRuntimeHandle());
        } finally {
            releaseFirst.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void destroysDifferentWorkspacesWithoutGlobalLock() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        var directories =
                new ProjectDirectoryService(
                        localRoot.toString(), root.resolve("host").toString());
        SandboxProperties properties = new SandboxProperties();
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        DockerClient docker = mock(DockerClient.class);
        AtomicInteger containerSequence = new AtomicInteger();
        when(docker.createContainerCmd(anyString()))
                .thenAnswer(
                        ignored ->
                                createCommand(
                                        "container-" + containerSequence.incrementAndGet()));
        when(docker.startContainerCmd(anyString()))
                .thenAnswer(ignored -> mock(StartContainerCmd.class));
        CountDownLatch firstRemovalStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstRemoval = new CountDownLatch(1);
        RemoveContainerCmd firstRemove = mock(RemoveContainerCmd.class);
        when(firstRemove.withForce(true)).thenReturn(firstRemove);
        when(firstRemove.withRemoveVolumes(true)).thenReturn(firstRemove);
        doAnswer(
                        invocation -> {
                            firstRemovalStarted.countDown();
                            releaseFirstRemoval.await(5, TimeUnit.SECONDS);
                            return null;
                        })
                .when(firstRemove)
                .exec();
        RemoveContainerCmd secondRemove = mock(RemoveContainerCmd.class);
        when(secondRemove.withForce(true)).thenReturn(secondRemove);
        when(secondRemove.withRemoveVolumes(true)).thenReturn(secondRemove);
        when(docker.removeContainerCmd("container-1")).thenReturn(firstRemove);
        when(docker.removeContainerCmd("container-2")).thenReturn(secondRemove);
        DockerContainerRuntime runtime =
                new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories);
        SandboxAllocation first = allocation(projectId + "/workspaces/1");
        SandboxAllocation second = allocation(projectId + "/workspaces/2");
        runtime.create(first);
        runtime.create(second);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstDestruction =
                    executor.submit(() -> runtime.destroy(first.getId()));
            assertTrue(firstRemovalStarted.await(5, TimeUnit.SECONDS));

            Future<?> secondDestruction =
                    executor.submit(() -> runtime.destroy(second.getId()));
            secondDestruction.get(2, TimeUnit.SECONDS);

            releaseFirstRemoval.countDown();
            firstDestruction.get(5, TimeUnit.SECONDS);
        } finally {
            releaseFirstRemoval.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void createSkipsGitIdentityAndCacheMountsWhenDisabled() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        String storageKey = projectId + "/workspaces/11";
        SandboxProperties properties = new SandboxProperties();
        properties.setPersistentCaches(false);
        properties.setGitIdentityName("");
        properties.setGitIdentityEmail("");
        var directories =
                new ProjectDirectoryService(
                        localRoot.toString(), root.resolve("host").toString());
        DockerClient docker = mock(DockerClient.class);
        CreateContainerCmd createCmd = stubContainerCreation(docker);
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);

        new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories)
                .create(allocation(storageKey));

        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createCmd).withHostConfig(hostConfigCaptor.capture());
        assertEquals(
                List.of(
                        "/qgents/project/.git",
                        "/qgents/project/workspaces/11",
                        "/workspace"),
                Arrays.stream(hostConfigCaptor.getValue().getBinds())
                        .map(bind -> bind.getVolume().getPath())
                        .toList());
        assertThat(localRoot.resolve(projectId + "/caches/gitconfig")).doesNotExist();

        ArgumentCaptor<List<String>> environmentCaptor = ArgumentCaptor.forClass(List.class);
        verify(createCmd).withEnv(environmentCaptor.capture());
        assertEquals(List.of(), environmentCaptor.getValue());
    }

    @Test
    void destroyKeepsProjectCaches() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        String storageKey = projectId + "/workspaces/11";
        SandboxProperties properties = new SandboxProperties();
        var directories =
                new ProjectDirectoryService(
                        localRoot.toString(), root.resolve("host").toString());
        DockerClient docker = mock(DockerClient.class);
        stubContainerCreation(docker);
        RemoveContainerCmd removeCmd = mock(RemoveContainerCmd.class);
        when(removeCmd.withForce(true)).thenReturn(removeCmd);
        when(removeCmd.withRemoveVolumes(true)).thenReturn(removeCmd);
        when(docker.removeContainerCmd("container-1")).thenReturn(removeCmd);
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);

        DockerContainerRuntime runtime =
                new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories);
        SandboxAllocation allocation = allocation(storageKey);
        runtime.create(allocation);
        Path localCaches = localRoot.resolve(projectId + "/caches");

        runtime.destroy(allocation.getId());

        assertThat(localCaches.resolve("m2")).isDirectory();
        assertThat(localCaches.resolve("gitconfig")).exists();
    }

    @Test
    void gitIdentityIsFallbackBelowRepositoryIdentity() throws Exception {
        Path localRoot = Files.createDirectory(root.resolve("local"));
        Long projectId = TestIds.next();
        String storageKey = projectId + "/workspaces/11";
        String identityName = "Name #tag \"quoted\" \\ slash";
        String identityEmail = "agent+qa@example.com";
        SandboxProperties properties = new SandboxProperties();
        properties.setGitIdentityName(identityName);
        properties.setGitIdentityEmail(identityEmail);
        var directories =
                new ProjectDirectoryService(localRoot.toString(), localRoot.toString());
        DockerClient docker = mock(DockerClient.class);
        stubContainerCreation(docker);
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        new DockerContainerRuntime(
                        docker,
                        properties,
                        paths,
                        new SandboxBindFactory(paths, properties),
                        directories)
                .create(allocation(storageKey));

        Path gitConfig = localRoot.resolve(projectId + "/caches/gitconfig");
        Path repo = Files.createDirectory(root.resolve("repo"));
        Path home = Files.createDirectory(root.resolve("home"));
        Map<String, String> environment =
                Map.of(
                        "GIT_CONFIG_SYSTEM", gitConfig.toAbsolutePath().toString(),
                        "GIT_CONFIG_GLOBAL",
                                root.resolve("global-gitconfig").toAbsolutePath().toString(),
                        "HOME", home.toAbsolutePath().toString(),
                        "GIT_TERMINAL_PROMPT", "0");

        git(environment, repo, "init", "-q", ".");
        git(environment, repo, "commit", "--allow-empty", "-qm", "fallback");
        assertEquals(
                identityName + " <" + identityEmail + ">",
                git(environment, repo, "log", "-1", "--format=%an <%ae>"));

        git(environment, repo, "config", "user.name", "Repo Local");
        git(environment, repo, "config", "user.email", "local@example.com");
        git(environment, repo, "commit", "--allow-empty", "-qm", "local");
        assertEquals(
                "Repo Local <local@example.com>",
                git(environment, repo, "log", "-1", "--format=%an <%ae>"));
    }

    private String git(Map<String, String> environment, Path directory, String... arguments)
            throws Exception {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(arguments));
        ProcessBuilder builder =
                new ProcessBuilder(command)
                        .directory(directory.toFile())
                        .redirectErrorStream(true);
        builder.environment()
                .keySet()
                .removeIf(
                        key ->
                                key.startsWith("GIT_CONFIG_")
                                        || key.startsWith("GIT_AUTHOR_")
                                        || key.startsWith("GIT_COMMITTER_"));
        builder.environment().putAll(environment);
        Process process;
        try {
            process = builder.start();
        } catch (IOException unavailable) {
            Assumptions.assumeTrue(false, "当前环境没有可用的 git: " + unavailable.getMessage());
            return "";
        }
        String output =
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                        .trim();
        int exit = process.waitFor();
        assertEquals(0, exit, () -> "git " + String.join(" ", arguments) + " 失败: " + output);
        return output;
    }

    private CreateContainerCmd stubContainerCreation(DockerClient docker) {
        CreateContainerCmd createCmd = createCommand("container-1");
        StartContainerCmd startCmd = mock(StartContainerCmd.class);
        when(docker.createContainerCmd(anyString())).thenReturn(createCmd);
        when(docker.startContainerCmd(anyString())).thenReturn(startCmd);
        return createCmd;
    }

    private CreateContainerCmd createCommand(String containerId) {
        CreateContainerCmd command = mock(CreateContainerCmd.class);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn(containerId);
        when(command.exec()).thenReturn(response);
        when(command.withName(any())).thenReturn(command);
        when(command.withUser(any())).thenReturn(command);
        when(command.withWorkingDir(any())).thenReturn(command);
        when(command.withEnv(anyList())).thenReturn(command);
        when(command.withLabels(any())).thenReturn(command);
        when(command.withHostConfig(any(HostConfig.class))).thenReturn(command);
        when(command.withCmd("sleep", "infinity")).thenReturn(command);
        return command;
    }

    private SandboxAllocation allocation(String storageKey) {
        return new SandboxAllocation(
                UUID.randomUUID(),
                TestIds.next(),
                storageKey,
                "dev-tools",
                "READY",
                "DOCKER",
                Instant.EPOCH,
                Instant.EPOCH,
                Instant.EPOCH,
                Instant.EPOCH,
                Duration.ofMinutes(1),
                null);
    }

    private HostConfig createdHostConfig(SandboxProperties properties) {
        var directories = new ProjectDirectoryService(root.toString(), root.resolve("host").toString());
        WorkspacePathResolver paths = new WorkspacePathResolver(directories);
        DockerClient docker = mock(DockerClient.class);
        CreateContainerCmd command = stubContainerCreation(docker);
        new DockerContainerRuntime(docker, properties, paths,
            new SandboxBindFactory(paths, properties), directories)
            .create(allocation(TestIds.next() + "/workspaces/11"));
        var captured = ArgumentCaptor.forClass(HostConfig.class);
        verify(command).withHostConfig(captured.capture());
        HostConfig config = captured.getValue();
        if (!properties.isPersistentCaches()) {
            assertThat(Arrays.stream(config.getBinds()).map(bind -> bind.getVolume().getPath()))
                .doesNotContain("/home/developer/.m2", "/home/developer/.gradle", "/home/developer/.npm",
                    "/home/developer/.cache", "/opt/pnpm");
        }
        return config;
    }
}
