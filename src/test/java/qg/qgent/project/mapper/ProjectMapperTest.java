package qg.qgent.project.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import qg.qgent.project.entity.ProjectEntity;
import qg.qgent.support.IsolatedMysql;

class ProjectMapperTest {

    @Test
    void lockingQueryLoadsAvatarAndUpdateByIdClearsNullAvatar() throws Exception {
        try (var db = new IsolatedMysql(ProjectMapper.class)) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash) VALUES (1,'a@example.org','A','unused');
                    INSERT INTO projects(id,created_by,name,avatar_url)
                      VALUES (1,1,'项目','https://assets.example/p.png');
                    """);
            }
            ProjectMapper mapper = db.mapper(ProjectMapper.class);

            ProjectEntity locked = mapper.selectByIdForUpdate(1L);
            assertThat(locked.getName()).isEqualTo("项目");
            assertThat(locked.getAvatarUrl()).isEqualTo("https://assets.example/p.png");

            locked.setAvatarUrl(null);
            mapper.updateById(locked);
            assertThat(mapper.selectById(1L).getAvatarUrl()).isNull();
        }
    }
}
