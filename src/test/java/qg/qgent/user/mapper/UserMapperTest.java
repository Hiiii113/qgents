package qg.qgent.user.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import qg.qgent.support.MapperTestSupport;
import qg.qgent.support.TestIds;
import qg.qgent.user.entity.UserEntity;

class UserMapperTest {
    @Test
    void lockingQueryLoadsUserProfile() {
        var configuration = MapperTestSupport.configuration(UserMapper.class);
        var locking =
                configuration.getMappedStatement(UserMapper.class.getName() + ".selectByIdForUpdate");
        assertThat(locking.getBoundSql(Map.of("userId", TestIds.next())).getSql())
                .contains("email", "display_name", "avatar_url", "FOR UPDATE");
        assertThat(locking.getResultMaps().getFirst().getType()).isEqualTo(UserEntity.class);
        assertThat(configuration.isMapUnderscoreToCamelCase()).isTrue();
    }
}
