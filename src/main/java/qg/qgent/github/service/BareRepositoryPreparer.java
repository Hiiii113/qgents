package qg.qgent.github.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.storage.ProjectDirectoryService;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 在后端进程所在环境直接执行 git，把导入仓库拉取到项目共享 bare 仓。
 * 先写入同目录临时目录，全部命令成功后再整体改名；失败或超时只清理临时目录。
 */
@Slf4j
@Service
public class BareRepositoryPreparer {
    private static final int OUTPUT_TAIL_CHARS = 4096;
    private static final int MESSAGE_DETAIL_CHARS = 500;

    private final ProjectDirectoryService directories;

    public BareRepositoryPreparer(ProjectDirectoryService directories) {
        this.directories = directories;
    }

    /**
     * 在 timeout 内执行 init/config/fetch；超时会终止 git 进程树并清理临时目录。
     */
    public void prepare(
        Long projectId,
        Long providerRepositoryId,
        String remoteUrl,
        String token,
        Duration timeout) {
        Path gitRoot = directories.gitRoot(projectId);
        deleteStaleTemps(gitRoot, providerRepositoryId);
        Path target = gitRoot.resolve(providerRepositoryId + ".git");
        Path temp = gitRoot.resolve(providerRepositoryId + ".git.tmp-" + UUID.randomUUID());
        long deadlineNanos = System.nanoTime() + timeout.toNanos();
        try {
            run(
                List.of("git", "init", "--bare", "--quiet", temp.toString()),
                Map.of(),
                deadlineNanos);
            String gitDir = "--git-dir=" + temp;
            run(
                List.of("git", gitDir, "config", "remote.origin.url", remoteUrl),
                Map.of(),
                deadlineNanos);
            run(
                List.of(
                    "git",
                    gitDir,
                    "config",
                    "remote.origin.fetch",
                    GitHubRepositoryService.FETCH_REFSPEC),
                Map.of(),
                deadlineNanos);
            run(
                List.of(
                    "git",
                    gitDir,
                    "fetch",
                    "--quiet",
                    "--no-tags",
                    "origin",
                    GitHubRepositoryService.FETCH_REFSPEC),
                GitHubRepositoryService.gitAuthEnvironment(token),
                deadlineNanos);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            log.info(
                "import bare repository prepared projectId={} repositoryId={}",
                projectId,
                providerRepositoryId);
        } catch (IOException exception) {
            log.warn(
                "import bare repository storage failed projectId={} repositoryId={}",
                projectId,
                providerRepositoryId,
                exception);
            throw new ApiException(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "REPOSITORY_IMPORT_STORAGE_FAILED",
                "仓库数据保存失败");
        } finally {
            deleteQuietly(temp);
        }
    }

    private void run(List<String> command, Map<String, String> environment, long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0) throw timedOut();
        Process process;
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().putAll(environment);
            process = builder.start();
        } catch (IOException exception) {
            throw new ApiException(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "REPOSITORY_GIT_UNAVAILABLE",
                "无法执行 git 命令，请检查后端是否已安装 git");
        }
        StringBuffer output = new StringBuffer();
        Thread reader =
            Thread.ofVirtual().start(() -> drain(process.getInputStream(), output));
        boolean timedOut;
        try {
            timedOut = !process.waitFor(remainingNanos, TimeUnit.NANOSECONDS);
            if (timedOut) killTree(process);
        } catch (InterruptedException exception) {
            killTree(process);
            Thread.currentThread().interrupt();
            throw new ApiException(
                HttpStatus.INTERNAL_SERVER_ERROR, "REPOSITORY_IMPORT_INTERRUPTED", "仓库导入被中断");
        }
        joinReader(reader);
        if (timedOut) throw timedOut();
        if (process.exitValue() != 0) {
            String detail = tail(output);
            throw new ApiException(
                HttpStatus.BAD_GATEWAY,
                "REPOSITORY_FETCH_FAILED",
                detail.isEmpty() ? "无法从远端获取仓库" : "无法从远端获取仓库：" + detail);
        }
    }

    private void drain(InputStream input, StringBuffer output) {
        char[] buffer = new char[512];
        try (var reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            int read;
            while ((read = reader.read(buffer)) != -1) {
                synchronized (output) {
                    output.append(buffer, 0, read);
                    if (output.length() > OUTPUT_TAIL_CHARS) {
                        output.delete(0, output.length() - OUTPUT_TAIL_CHARS);
                    }
                }
            }
        } catch (IOException ignored) {
            // 进程结束或被杀时管道关闭，保留已读取的输出即可。
        }
    }

    private void joinReader(Thread reader) {
        try {
            reader.join(TimeUnit.SECONDS.toMillis(1));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private String tail(StringBuffer output) {
        String text;
        synchronized (output) {
            text = output.toString().trim();
        }
        if (text.length() > MESSAGE_DETAIL_CHARS) {
            text = text.substring(text.length() - MESSAGE_DETAIL_CHARS);
        }
        return text;
    }

    private void killTree(Process process) {
        process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        try {
            process.waitFor(2, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private void deleteStaleTemps(Path gitRoot, Long providerRepositoryId) {
        String prefix = providerRepositoryId + ".git.tmp-";
        try (Stream<Path> entries = Files.list(gitRoot)) {
            entries
                .filter(path -> path.getFileName().toString().startsWith(prefix))
                .forEach(this::deleteQuietly);
        } catch (IOException exception) {
            log.warn("failed to list stale import temp directories path={}", gitRoot, exception);
        }
    }

    private void deleteQuietly(Path path) {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!Files.exists(path)) return;
            try (Stream<Path> entries = Files.walk(path)) {
                for (Path entry : entries.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(entry);
                }
                return;
            } catch (IOException exception) {
                if (attempt == 2) {
                    log.warn("failed to clean import temp directory path={}", path, exception);
                    return;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private ApiException timedOut() {
        return new ApiException(
            HttpStatus.GATEWAY_TIMEOUT, "REPOSITORY_IMPORT_TIMED_OUT", "仓库代码拉取超时，请稍后重试");
    }
}
