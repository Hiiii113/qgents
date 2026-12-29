package qg.qgent.skill.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.project.storage.ProjectDirectoryService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.entity.SkillEntity;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.TestIds;
import qg.qgent.user.mapper.UserMapper;

import java.nio.file.Files;
import java.nio.file.Path;

class SkillServiceTest {
    private final SkillMapper mapper = mock(SkillMapper.class);
    private final ProjectAccessService access = mock(ProjectAccessService.class);
    private final EventService events = mock(EventService.class);
    private final Long projectId = TestIds.next(), owner = TestIds.next(), other = TestIds.next();
    @TempDir Path projectData;
    private SkillService service;

    @BeforeEach
    void setUp() throws Exception {
        var directories = new ProjectDirectoryService(projectData.toString(), projectData.toString());
        Path directory = Files.createDirectory(directories.skillsRoot(projectId).resolve("规范"));
        Files.writeString(directory.resolve("SKILL.md"), "内容");
        var storage = new SkillStorage(directories);
        var transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        service = new SkillService(mapper, access, new SkillViews(mock(UserMapper.class), storage), events,
            storage, new ProjectSkillLock(), transactions, new SkillImportProperties());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void adminsCannotReadOrManageSkillsFromAnotherProject(String status) {
        SkillEntity skill = skill(status);
        Long otherProjectId = TestIds.next();
        when(access.requireProjectMember(otherProjectId, other)).thenReturn("PROJECT_ADMIN");
        assertSkillNotFound(() -> service.get(other, otherProjectId, skill.getId()));
        assertSkillNotFound(() -> service.readFile(other, otherProjectId, skill.getId(), "SKILL.md"));
        assertSkillNotFound(() -> service.delete(other, otherProjectId, skill.getId()));
        assertSkillNotFound(() -> service.disable(other, otherProjectId, skill.getId()));
        assertSkillNotFound(() -> service.enable(other, otherProjectId, skill.getId()));
    }

    @Test
    void absentCreatorReturnsNullSummary() {
        SkillEntity skill = skill("ACTIVE");
        assertThat(service.get(owner, projectId, skill.getId()).creator()).isNull();
    }

    private void assertSkillNotFound(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, error ->
                assertThat(error.status()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    private SkillEntity skill(String status) {
        SkillEntity skill = new SkillEntity();
        skill.setId(TestIds.next());
        skill.setProjectId(projectId);
        skill.setCreatedBy(owner);
        skill.setName("规范");
        skill.setDirectoryName("规范");
        skill.setStatus(status);
        when(mapper.selectById(skill.getId())).thenReturn(skill);
        return skill;
    }
}
