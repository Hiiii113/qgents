package qg.qgent.chat.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 项目 Topic 与私聊会话；私聊只是另一种会话，participant 关系在 direct_conversations。
 * <p>
 * 默认 Topic 共享项目成员；受限 Topic 仅包含受邀用户和 Agent。
 */
@Data
@TableName("topics")
public class TopicEntity {
    public static final String KIND_TOPIC = "TOPIC";
    public static final String KIND_DIRECT = "DIRECT";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long projectId;
    private Long createdBy;

    private Boolean defaultTopic = true;
    private String kind = KIND_TOPIC;
    private String name;
    private LocalDateTime lastMessageAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /**
     * 私聊会话与 Topic 共用 topics/messages 行，Topic 专属能力（成员邀请、Topic 记忆）据此排除。
     */
    public boolean isDirect() {
        return KIND_DIRECT.equals(kind);
    }
}
