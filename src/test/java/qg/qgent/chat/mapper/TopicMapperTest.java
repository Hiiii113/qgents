package qg.qgent.chat.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import qg.qgent.support.MapperTestSupport;
import qg.qgent.support.TestIds;

/**
 * 项目 Topic 列表按成员身份过滤，并排除私聊。
 */
class TopicMapperTest {

    private MybatisConfiguration configuration;

    @BeforeEach
    void setUp() {
        configuration = MapperTestSupport.configuration(TopicMapper.class);
    }

    @Test
    void projectTopicListExcludesDirectConversations() {
        assertThat(sql("listVisibleByProject", Map.of("projectId", TestIds.next(), "userId", TestIds.next())))
                .contains("project_id = ?", "kind = 'TOPIC'", "u.user_id = ?");
    }

    private String sql(String method, Map<String, Object> parameters) {
        return configuration
                .getMappedStatement(TopicMapper.class.getName() + "." + method)
                .getBoundSql(parameters)
                .getSql();
    }
}
