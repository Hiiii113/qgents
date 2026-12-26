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

class SkillReviewMysqlIntegrationTest {
    private static final String UPDATED = "---\nname: revised\ndescription: Revised\n---\nNew content";

    @ParameterizedTest
    @ValueSource(strings = {"approve-over-reject", "approve-over-edit", "edit-over-approve"})
    void onlyOneOperationBasedOnTheSameSkillVersionSucceeds(String race) throws Exception {
        try (var db = new IsolatedMysql()) {
            try (var connection = db.openConnection(); var statement = connection.createStatement()) {
                statement.execute("""
                    INSERT INTO users(id,email,display_name,password_hash)
                      VALUES (1,'owner@example.org','Owner','unused'),(2,'admin@example.org','Admin','unused'),
                             (3,'other@example.org','Other','unused');
                    INSERT INTO projects(id,created_by,name) VALUES (1,1,'Project');
                    INSERT INTO skills(id,project_id,created_by,name,description,content,visibility,status)
                      VALUES (1,1,1,'Before','Description','Old content','PROJECT_SHARED','PENDING_REVIEW');
                    """);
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

            Supplier<SkillResponse> approve = () -> service.approve(2L, 1L, 1L);
            Supplier<SkillResponse> reject = () -> service.reject(3L, 1L, 1L, "changes requested");
            Supplier<SkillResponse> edit = () -> service.update(1L, 1L, 1L,
                new SkillUpdateRequest(UPDATED, List.of("review")));
            Supplier<SkillResponse> loser = switch (race) {
                case "approve-over-reject" -> reject;
                case "approve-over-edit" -> edit;
                case "edit-over-approve" -> approve;
                default -> throw new AssertionError(race);
            };
            boolean editingWins = "edit-over-approve".equals(race);
            try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
                var stale = worker.submit(() -> tx.execute(status -> loser.get()));
                try {
                    assertThat(staleRead.await(5, TimeUnit.SECONDS)).isTrue();
                    tx.execute(status -> (editingWins ? edit : approve).get());
                } finally {
                    proceed.countDown();
                }
                assertThatThrownBy(() -> stale.get(5, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class).cause().isInstanceOf(ApiException.class)
                    .extracting("code").isEqualTo("SKILL_CHANGED");
            }

            var saved = rows.selectById(1L);
            assertThat(saved.getStatus()).isEqualTo(editingWins ? "PENDING_REVIEW" : "PUBLISHED");
            assertThat(saved.getReviewerId()).isEqualTo(editingWins ? null : 2L);
            assertThat(saved.getRejectionReason()).isNull();
            assertThat(saved.getContent()).isEqualTo(editingWins ? UPDATED : "Old content");
            if (editingWins) assertThat(saved.getTags()).containsExactly("review");
            verify(events).publish(eq(1L), isNull(), eq(editingWins ? "skill.updated" : "skill.published"),
                eq("1"), any());
            verifyNoMoreInteractions(events);
        }
    }
}
