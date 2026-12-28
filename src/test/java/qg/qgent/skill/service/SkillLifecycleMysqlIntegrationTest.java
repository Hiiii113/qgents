package qg.qgent.skill.service;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.service.ProjectAccessService;
import qg.qgent.realtime.service.EventService;
import qg.qgent.skill.dto.SkillResponse;
import qg.qgent.skill.dto.SkillUpdateRequest;
import qg.qgent.skill.mapper.SkillMapper;
import qg.qgent.support.IsolatedMysql;
import qg.qgent.user.mapper.UserMapper;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SkillLifecycleMysqlIntegrationTest {
    private static final String UPDATED = "---\nname: revised\ndescription: Revised\n---\nNew content";

    @ParameterizedTest
    @ValueSource(strings = {"disable-over-disable", "disable-over-edit", "edit-over-disable", "enable-over-enable"})
    void onlyOneOperationBasedOnTheSameSkillVersionSucceeds(String race) throws Exception {
        boolean enabling = "enable-over-enable".equals(race);
        String initialStatus = enabling ? "DISABLED" : "ACTIVE";
        try (var db = new IsolatedMysql()) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'owner@example.org','Owner','unused'),(2,'admin@example.org','Admin','unused'),
                             (3,'other@example.org','Other','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                    INSERT INTO skills(id,project_id,created_by,name,description,content,visibility,status)
                      VALUES (1,1,1,'Before','Description','Old content','PROJECT_SHARED','%s');
                    """.formatted(initialStatus));
            }
            var session = db.transactionalSession(SkillMapper.class, UserMapper.class);
            var rows = session.getMapper(SkillMapper.class);
            var events = mock(EventService.class);
            var mapper = mock(SkillMapper.class, delegatesTo(rows));
            var service = new SkillService(mapper, mock(ProjectAccessService.class),
                new SkillViews(session.getMapper(UserMapper.class)), events);
            var tx = db.transactions();
            var staleRead = new CountDownLatch(1);
            var proceed = new CountDownLatch(1);
            var firstRead = new AtomicBoolean(true);
            doAnswer(invocation -> {
                var skill = rows.selectById(1L);
                if (firstRead.getAndSet(false)) {
                    staleRead.countDown();
                    assertThat(proceed.await(5, TimeUnit.SECONDS)).isTrue();
                }
                return skill;
            }).when(mapper).selectById(1L);

            Supplier<SkillResponse> changeStatus = () ->
                enabling ? service.enable(2L, 1L, 1L) : service.disable(2L, 1L, 1L);
            Supplier<SkillResponse> edit = () -> service.update(1L, 1L, 1L,
                new SkillUpdateRequest(UPDATED, List.of("edited")));
            boolean editingWins = "edit-over-disable".equals(race);
            Supplier<SkillResponse> loser = "disable-over-edit".equals(race) ? edit : changeStatus;
            try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
                var stale = worker.submit(() -> tx.execute(status -> loser.get()));
                try {
                    assertThat(staleRead.await(5, TimeUnit.SECONDS)).isTrue();
                    tx.execute(status -> (editingWins ? edit : changeStatus).get());
                } finally {
                    proceed.countDown();
                }
                assertThatThrownBy(() -> stale.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).cause().isInstanceOf(ApiException.class)
                    .extracting("code").isEqualTo("SKILL_CHANGED");
            }

            SkillResponse saved = service.get(1L, 1L, 1L);
            assertThat(saved.status()).isEqualTo(editingWins || enabling ? "ACTIVE" : "DISABLED");
            assertThat(saved.content()).isEqualTo(editingWins ? UPDATED : "Old content");
            if (editingWins) assertThat(saved.tags()).containsExactly("edited");
            String event = editingWins ? "skill.updated" : enabling ? "skill.enabled" : "skill.disabled";
            verify(events).publish(eq(1L), isNull(), eq(event), eq("1"), any());
            verifyNoMoreInteractions(events);
        }
    }
}
