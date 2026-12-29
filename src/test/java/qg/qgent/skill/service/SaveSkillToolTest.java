package qg.qgent.skill.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import qg.qgent.harness.tool.ToolCallback;
import qg.qgent.harness.tool.ToolRegistry;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.mapper.ProjectMemberMapper;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.dto.ContextSkill;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.skill.tool.SaveSkillTool;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SaveSkillToolTest {
    @TempDir Path projectData;

    @Test
    void registersAndRefreshesSkillsAndRejectsDuplicateNames() throws Exception {
        try (var db = new IsolatedMysql()) {
            db.seedPlanMembers();
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("INSERT INTO project_members(project_id,user_id,role) VALUES (1,1,'PROJECT_MEMBER')");
            }
            var session = db.transactionalSession(SkillMapper.class, UserMapper.class,
                ProjectMapper.class, ProjectMemberMapper.class);
            var events = mock(EventService.class);
            var service = service(session.getMapper(SkillMapper.class), session.getMapper(UserMapper.class),
                new ProjectAccessService(session.getMapper(ProjectMapper.class), session.getMapper(ProjectMemberMapper.class)),
                events, db.transactions().getTransactionManager());
            var tool = callback(service);
            Path entry = write("review", "---\nname: Review\ndescription: First pass\n---\nReview the draft.");
            assertThat(service.publishedCatalog(1L, 1L)).isEmpty();

            var created = tool.execute("{\"directory\":\"review\"}");
            assertThat(created.isOk()).isTrue();
            assertThat(created.text()).contains("Registered", "/qgents/skills/review");
            var initial = service.list(1L, 1L, "ACTIVE").getFirst();
            assertThat(initial.name()).isEqualTo("Review");
            assertThat(initial.description()).isEqualTo("First pass");
            verify(events).publish(eq(1L), isNull(), eq("skill.created"), eq(initial.id()), any());

            service.disable(1L, 1L, Long.valueOf(initial.id()));
            var disabled = service.list(1L, 1L, "DISABLED").getFirst();
            String revised = "---\nname: Patch Review\ndescription: Second pass\n---\nReview the patch.";
            Files.writeString(entry, revised);
            var updated = tool.execute("{\"directory\":\" /qgents/skills/review/ \"}");
            assertThat(updated.isOk()).isTrue();
            assertThat(updated.text()).contains("Updated", "/qgents/skills/review");
            assertThat(service.list(1L, 1L, null)).singleElement().satisfies(saved -> {
                assertThat(saved.id()).isEqualTo(initial.id());
                assertThat(saved.directoryName()).isEqualTo("review");
                assertThat(saved.name()).isEqualTo("Patch Review");
                assertThat(saved.description()).isEqualTo("Second pass");
                assertThat(saved.status()).isEqualTo("DISABLED");
                assertThat(saved.updatedAt()).isAfter(disabled.updatedAt());
            });
            assertThat(Files.readString(entry)).isEqualTo(revised);
            verify(events).publish(eq(1L), isNull(), eq("skill.updated"), eq(initial.id()), any());

            write("duplicate", "---\nname: patch review\ndescription: Duplicate\n---\nAnother guide.");
            var duplicate = tool.execute("{\"directory\":\"duplicate\"}");
            assertThat(duplicate.errorCode()).isEqualTo("SKILL_NAME_CONFLICT");
            assertThat(duplicate.text()).contains("already exists");
            assertThat(service.list(1L, 1L, null)).hasSize(1);
            verify(events, times(1)).publish(eq(1L), isNull(), eq("skill.created"), anyString(), any());

            service.enable(1L, 1L, Long.valueOf(initial.id()));
            assertThat(service.publishedCatalog(1L, 1L)).containsExactly(
                new ContextSkill(Long.valueOf(initial.id()), "Patch Review", "Second pass"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"../outside", "review/nested", "/qgents/skills", "/qgents/skills/", "/qgents/skills/../outside"})
    void rejectsPathsThatAreNotDirectSkillDirectories(String input) {
        assertThat(callback(validationService()).execute("{\"directory\":\"" + input + "\"}").errorCode())
            .isEqualTo("INVALID_SKILL_PATH");
    }

    @Test
    void requiresAnEntrypointWithValidFrontmatterBodyAndSize() throws Exception {
        var tool = callback(validationService());
        Files.createDirectories(projectData.resolve("1/skills/draft"));
        String arguments = "{\"directory\":\"draft\"}";
        assertThat(tool.execute(arguments).errorCode()).isEqualTo("SKILL_FILE_NOT_FOUND");
        write("draft", "---\nname: Draft\n---\nMissing description");
        assertThat(tool.execute(arguments).errorCode()).isEqualTo("INVALID_SKILL_DOCUMENT");
        write("draft", "---\nname: Draft\ndescription: Test\n---\n   \n");
        assertThat(tool.execute(arguments).errorCode()).isEqualTo("INVALID_SKILL_DOCUMENT");
        write("draft", "---\nname: Draft\ndescription: Test\n---\n" + "字".repeat(90_000));
        assertThat(tool.execute(arguments).errorCode()).isEqualTo("INVALID_SKILL_DOCUMENT");
    }

    private ToolCallback callback(SkillService service) {
        var registry = new ToolRegistry(new ObjectMapper());
        registry.register(new SaveSkillTool(service, 1L, 1L));
        return registry.callbacks().stream().filter(tool -> tool.name().equals("save_skill"))
            .findFirst().orElseThrow();
    }

    private Path write(String directory, String document) throws Exception {
        var path = Files.createDirectories(projectData.resolve("1/skills").resolve(directory));
        return Files.writeString(path.resolve("SKILL.md"), document);
    }

    private SkillService validationService() {
        return service(mock(SkillMapper.class), mock(UserMapper.class), mock(ProjectAccessService.class),
            mock(EventService.class), mock(PlatformTransactionManager.class));
    }

    private SkillService service(SkillMapper mapper, UserMapper users, ProjectAccessService access,
                                 EventService events, PlatformTransactionManager transactions) {
        var storage = new SkillStorage(new ProjectDirectoryService(projectData.toString(), projectData.toString()));
        return new SkillService(mapper, access, new SkillViews(users, storage), events, storage,
            new ProjectSkillLock(), transactions, new SkillImportProperties());
    }
}
