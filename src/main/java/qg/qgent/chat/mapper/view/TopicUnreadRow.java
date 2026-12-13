package qg.qgent.chat.mapper.view;

import lombok.Data;

/**
 * 群未读计数查询结果行：{@code MessageMapper.countUnreadByTopicIds} 的映射结果。
 * <p>
 * 仅返回未读数 &gt; 0 的群；由 Service 转换为 {@code topicId → unread} 映射，
 * 对无记录群补 0。
 */
@Data
public class TopicUnreadRow {

    // 所属项目Topic ID。
    private Long topicId;

    // 该 Topic未读消息数（sequence_no > 已读游标 且非本人）。
    private Long unread;
}
