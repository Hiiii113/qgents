package qg.qgent.workspace.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/** 项目中的持久化工作目录；会话自有工作区归属一个 Topic 或私聊，额外隔离工作区不归属会话。 */
@Data
@TableName("workspaces")
public class WorkspaceEntity {
    // 工作区 ID。
    @TableId(type = IdType.AUTO)
    private Long id;

    // 所属项目。
    private Long projectId;
    // 所属会话；额外隔离工作区为空。
    private Long topicId;
    // 创建时间（UTC）。
    private LocalDateTime createdAt;
    // 更新时间（UTC）。
    private LocalDateTime updatedAt;
}
