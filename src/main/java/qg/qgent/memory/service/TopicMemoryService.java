package qg.qgent.memory.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.chat.service.TopicService;
import qg.qgent.memory.dto.TopicMemoryResponse;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;

import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Topic记忆：每个 Topic在项目目录 topics/&lt;topicId&gt;/memory.md 保存独立正文，
 * 同目录的 memory-meta.json 记录 revision 和提炼进度。
 * <p>
 * 同一 Topic的读改写由进程内的Topic 锁串行；后台提炼再以 revision 做乐观锁，
 * 提炼期间 Agent 改过正文时放弃旧结果，不覆盖新改动。
 */
@Service
public class TopicMemoryService {

    private final ProjectAccessService access;
    private final TopicService topics;
    private final ProjectDirectoryService directories;
    private final MemoryDocument document;
    private final TopicMemoryMetaStore metaStore;
    private final ConcurrentHashMap<Long, ReentrantLock> locks = new ConcurrentHashMap<>();

    public TopicMemoryService(
        ProjectAccessService access,
        TopicService topics,
        ProjectDirectoryService directories,
        MemoryDocument document,
        TopicMemoryMetaStore metaStore) {
        this.access = access;
        this.topics = topics;
        this.directories = directories;
        this.document = document;
        this.metaStore = metaStore;
    }

    /**
     * 管理员只读查看：项目管理员身份和来源Topic 成员身份必须同时满足。
     */
    public TopicMemoryResponse get(Long actor, Long projectId, Long topicId) {
        access.requireProjectAdmin(projectId, actor);
        // 私聊没有Topic 记忆，也不给管理员留越过双方的入口。
        topics.requireTopic(projectId, topicId, actor);
        return read(projectId, topicId);
    }

    /**
     * 读取Topic 记忆；尚未提炼时返回空正文。
     */
    public TopicMemoryResponse read(Long projectId, Long topicId) {
        Path directory = directories.topicRootPath(projectId, topicId);
        return new TopicMemoryResponse(
            id(projectId),
            id(topicId),
            document.read(directory),
            document.updatedAt(directory));
    }

    /**
     * 读取正文和当前 revision；两者在同一把Topic 锁内读取，后台提炼据此做乐观锁比对。
     */
    public TopicMemorySnapshot readWithRevision(Long projectId, Long topicId) {
        Path directory = directories.topicRootPath(projectId, topicId);
        ReentrantLock lock = lock(topicId);
        lock.lock();
        try {
            return new TopicMemorySnapshot(
                document.read(directory),
                metaStore.read(directory).revision(),
                document.updatedAt(directory));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Agent 按片段改写Topic 记忆：持有Topic 锁，遵循唯一锚点规则，写入后 revision 自增。
     *
     * @return 写入后的 revision
     */
    public long edit(Long projectId, Long topicId, String anchor, String replacement) {
        Path directory = directories.topicRoot(projectId, topicId);
        ReentrantLock lock = lock(topicId);
        lock.lock();
        try {
            document.edit(directory, anchor, replacement);
            return bumpRevision(directory);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Agent 整篇重写Topic 记忆：持有Topic 锁，超出上下文预算时拒绝写入，成功后 revision 自增。
     *
     * @return 写入后的 revision
     */
    public long writeByAgent(Long projectId, Long topicId, String content) {
        Path directory = directories.topicRoot(projectId, topicId);
        ReentrantLock lock = lock(topicId);
        lock.lock();
        try {
            document.write(directory, content);
            return bumpRevision(directory);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 后台提炼写回：持有Topic 锁，只有当前 revision 仍是提炼开始时读到的版本才写入。
     * <p>
     * 版本不一致说明提炼期间 Agent 改过正文，本次结果作废并返回 false；
     * 版本一致时同时推进提炼水位 processedThrough。
     */
    @Transactional
    public boolean writeIfRevisionMatches(
        Long projectId,
        Long topicId,
        long expectedRevision,
        String newContent,
        long processedThrough) {
        access.requireActiveProjectForUpdate(projectId);
        Path directory = directories.topicRoot(projectId, topicId);
        ReentrantLock lock = lock(topicId);
        lock.lock();
        try {
            TopicMemoryMeta current = metaStore.read(directory);
            if (current.revision() != expectedRevision) {
                return false;
            }
            document.write(directory, newContent);
            metaStore.write(directory, current.written(processedThrough));
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 调度元数据；文件不存在时返回默认值。只读快照，写入统一走本类的Topic 锁方法。
     */
    public TopicMemoryMeta meta(Long projectId, Long topicId) {
        return metaStore.read(directories.topicRootPath(projectId, topicId));
    }

    /**
     * 项目记忆发现完成后记录读过的Topic 记忆版本和发现时间，不改变正文版本。
     */
    @Transactional
    public void markDiscovered(Long projectId, Long topicId, String version, Instant at) {
        access.requireActiveProjectForUpdate(projectId);
        Path directory = directories.topicRoot(projectId, topicId);
        ReentrantLock lock = lock(topicId);
        lock.lock();
        try {
            metaStore.write(directory, metaStore.read(directory).discovered(version, at));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Topic 成员校验：读写Topic 记忆的工具都要先经过这里，沿用Topic的成员规则。
     */
    public void requireMember(Long actor, Long projectId, Long topicId) {
        topics.requireTopic(projectId, topicId, actor);
    }

    private long bumpRevision(Path directory) {
        TopicMemoryMeta current = metaStore.read(directory);
        TopicMemoryMeta written = current.rewritten();
        metaStore.write(directory, written);
        return written.revision();
    }

    /**
     * Topic 锁：同一 Topic的读改写串行；按Topic ID 懒创建，进程内有效。
     */
    private ReentrantLock lock(Long topicId) {
        return locks.computeIfAbsent(topicId, ignored -> new ReentrantLock());
    }

    private String id(Long value) {
        return value == null ? null : value.toString();
    }
}
