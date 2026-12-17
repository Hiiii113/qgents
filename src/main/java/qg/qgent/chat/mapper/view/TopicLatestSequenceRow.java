package qg.qgent.chat.mapper.view;

import lombok.Data;

/**
 * Topic 最新消息序号批量查询结果行。
 */
@Data
public class TopicLatestSequenceRow {

    // 所属 Topic ID。
    private Long topicId;

    // Topic 内最大消息序号。
    private long latestSequence;
}
