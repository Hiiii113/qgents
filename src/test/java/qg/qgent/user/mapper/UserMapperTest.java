package qg.qgent.user.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.entity.UserEntity;

class UserMapperTest {

    @Test
    void lockingAndEmailQueriesLoadFullUserProfile() throws Exception {
        try (var db = new IsolatedMysql(UserMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,avatar_url,password_hash,status)
                      VALUES (1,'alice@example.org','Alice','https://assets.example/a.png','hash','ACTIVE');
                    """);
            }
            UserMapper mapper = db.mapper(UserMapper.class);

            UserEntity locked = mapper.selectByIdForUpdate(1L);
            assertThat(locked.getEmail()).isEqualTo("alice@example.org");
            assertThat(locked.getDisplayName()).isEqualTo("Alice");
            assertThat(locked.getAvatarUrl()).isEqualTo("https://assets.example/a.png");

            UserEntity byEmail = mapper.selectByEmail("alice@example.org");
            assertThat(byEmail.getId()).isEqualTo(1L);
            assertThat(byEmail.getAvatarUrl()).isEqualTo("https://assets.example/a.png");
        }
    }
}
