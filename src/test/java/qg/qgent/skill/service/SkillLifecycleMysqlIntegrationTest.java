package qg.qgent.skill.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessException;
import org.springframework.mock.web.MockMultipartFile;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SkillLifecycleMysqlIntegrationTest {
    @TempDir Path projectData;

    @Test
    void concurrentImportsOfSameNameCreateOneSkillOnDiskAndInTheIndex() throws Exception {
        try (var db = new IsolatedMysql(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var events = mock(EventService.class);
            var service = service(db, events);
            var start = new CyclicBarrier(2);
            var first = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.create(1L, 1L, file("First"));
            });
            var second = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.create(2L, 1L, file("Second"));
            });
            var firstResult = first.get(10, TimeUnit.SECONDS);
            var secondResult = second.get(10, TimeUnit.SECONDS);
            assertThat(firstResult.succeededCount() + secondResult.succeededCount()).isOne();
            var failed = firstResult.failedCount() == 0 ? secondResult : firstResult;
            assertThat(failed.failed()).singleElement().satisfies(
                error -> assertThat(error.code()).isEqualTo("SKILL_NAME_CONFLICT"));
            assertThat(service.list(2L, 1L, null)).singleElement().satisfies(
                saved -> assertThat(service.get(1L, 1L, Long.valueOf(saved.id())).content())
                    .endsWith(firstResult.succeededCount() == 1 ? "First" : "Second"));
            try (var paths = Files.list(projectData.resolve("1/skills"))) {
                assertThat(paths.map(Path::getFileName)).containsExactly(Path.of("same"));
            }
            verify(events).publish(eq(1L), isNull(), eq("skill.created"), anyString(), any());
        }
    }

    @Test
    void importAndDeleteLeaveOneConsistentStateWhenTheyRace() throws Exception {
        try (var db = new IsolatedMysql(); var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var service = service(db, mock(EventService.class));
            var initial = service.create(1L, 1L, file("Before")).succeeded().getFirst();
            var start = new CyclicBarrier(2);
            var deleted = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                service.delete(2L, 1L, Long.valueOf(initial.id()));
                return null;
            });
            var imported = workers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.create(1L, 1L, file("After"));
            });
            var result = imported.get(10, TimeUnit.SECONDS);
            deleted.get(10, TimeUnit.SECONDS);
            Path document = projectData.resolve("1/skills/same/SKILL.md");
            if (result.succeededCount() == 1) {
                assertThat(Files.readString(document)).endsWith("After");
                assertThat(service.list(2L, 1L, null)).containsExactlyElementsOf(result.succeeded());
            } else {
                assertThat(result.failed()).singleElement().satisfies(
                    error -> assertThat(error.code()).isEqualTo("SKILL_NAME_CONFLICT"));
                assertThat(document.getParent()).doesNotExist();
                assertThat(service.list(2L, 1L, null)).isEmpty();
            }
        }
    }

    @Test
    void failedDeleteRestoresFilesAndKeepsTheRegisteredSkill() throws Exception {
        try (var db = new IsolatedMysql()) {
            var events = mock(EventService.class);
            var service = service(db, events);
            var skill = service.create(1L, 1L, file("Original")).succeeded().getFirst();
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    CREATE TRIGGER reject_skill_delete BEFORE DELETE ON skills FOR EACH ROW
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Test delete failure'
                    """);
            }
            assertThatThrownBy(() -> service.delete(2L, 1L, Long.valueOf(skill.id())))
                .isInstanceOf(DataAccessException.class);
            assertThat(service.get(2L, 1L, Long.valueOf(skill.id())).content()).endsWith("Original");
            assertThat(Files.readString(projectData.resolve("1/skills/same/SKILL.md"))).endsWith("Original");
            verify(events, never()).publish(eq(1L), isNull(), eq("skill.deleted"), anyString(), any());
        }
    }

    private SkillService service(IsolatedMysql db, EventService events) throws Exception {
        try (var connection = db.openConnection(); var statement = connection.createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash) VALUES
                    (1,'owner@example.org','Owner','unused'),(2,'member@example.org','Member','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                INSERT INTO project_members(project_id,user_id,role) VALUES
                    (1,1,'PROJECT_ADMIN'),(1,2,'PROJECT_MEMBER');
                """);
        }
        var session = db.transactionalSession(SkillMapper.class, UserMapper.class,
            ProjectMapper.class, ProjectMemberMapper.class);
        var access = new ProjectAccessService(session.getMapper(ProjectMapper.class),
            session.getMapper(ProjectMemberMapper.class));
        var storage = new SkillStorage(new ProjectDirectoryService(projectData.toString(), projectData.toString()));
        return new SkillService(session.getMapper(SkillMapper.class), access,
            new SkillViews(session.getMapper(UserMapper.class), storage), events, storage,
            new ProjectSkillLock(), db.transactions().getTransactionManager());
    }

    private MockMultipartFile file(String body) {
        String document = "---\nname: same\ndescription: Test\n---\n" + body;
        return new MockMultipartFile("file", "SKILL.md", "text/markdown",
            document.getBytes(StandardCharsets.UTF_8));
    }
}
