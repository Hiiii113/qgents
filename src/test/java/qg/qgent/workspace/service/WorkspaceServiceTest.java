package qg.qgent.workspace.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import qg.qgent.support.TestIds;
import qg.qgent.workspace.entity.WorkspaceEntity;
import qg.qgent.workspace.mapper.WorkspaceMapper;

/** 工作区记录创建和选择校验，不准备物理目录或执行环境。 */
class WorkspaceServiceTest {

    private final WorkspaceMapper mapper = mock(WorkspaceMapper.class);
    private final WorkspaceService service = new WorkspaceService(mapper);

    @Test
    void creatingExtraWorkspaceDoesNotOwnAConversation() {
        Long projectId = TestIds.next();
        WorkspaceEntity created = service.create(projectId);

        assertThat(created.getProjectId()).isEqualTo(projectId);
        assertThat(created.getTopicId()).isNull();
        verify(mapper).insert(created);
    }

    @Test
    void conversationWorkspaceIsReusedWhenAlreadyRegistered() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        WorkspaceEntity existing = workspace(projectId, topicId);
        when(mapper.selectOne(any())).thenReturn(existing);

        assertThat(service.ensureForTopic(projectId, topicId)).isSameAs(existing);
        verify(mapper, never()).insert(any(WorkspaceEntity.class));
    }

    @Test
    void conversationWorkspaceIsCreatedLazilyAndUsesIdDirectory() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        when(mapper.selectOne(any())).thenReturn(null);

        WorkspaceEntity created = service.ensureForTopic(projectId, topicId);
        created.setId(41L);

        assertThat(created.getProjectId()).isEqualTo(projectId);
        assertThat(created.getTopicId()).isEqualTo(topicId);
        assertThat(WorkspaceService.directoryName(created)).isEqualTo("41");
        assertThat(WorkspaceService.storageKey(created)).isEqualTo(projectId + "/workspaces/41");
        verify(mapper).insert(created);
    }

    @Test
    void concurrentConversationCreationReadsWinner() {
        Long projectId = TestIds.next();
        Long topicId = TestIds.next();
        WorkspaceEntity winner = workspace(projectId, topicId);
        when(mapper.selectOne(any())).thenReturn(null, winner);
        when(mapper.insert(any(WorkspaceEntity.class)))
                .thenThrow(new DuplicateKeyException("topic already owns workspace"));

        assertThat(service.ensureForTopic(projectId, topicId)).isSameAs(winner);
        verify(mapper, org.mockito.Mockito.times(2)).selectOne(any());
    }

    @Test
    void findByTopicReturnsEmptyWithoutInsertingWhenAbsent() {
        when(mapper.selectOne(any())).thenReturn(null);

        assertThat(service.findByTopic(TestIds.next(), TestIds.next())).isEmpty();
        verify(mapper, never()).insert(any(WorkspaceEntity.class));
    }

    @Test
    void findReturnsMatchingProjectWorkspaceOnly() {
        Long projectId = TestIds.next();
        WorkspaceEntity existing = workspace(projectId, null);
        when(mapper.selectById(existing.getId())).thenReturn(existing);

        assertThat(service.find(projectId, existing.getId())).containsSame(existing);
        assertThat(service.find(TestIds.next(), existing.getId())).isEmpty();
        assertThat(service.find(projectId, TestIds.next())).isEmpty();
    }

    @Test
    void selectingWorkspaceChecksProjectOwnership() {
        Long projectId = TestIds.next();
        WorkspaceEntity existing = workspace(projectId, null);
        when(mapper.selectById(existing.getId())).thenReturn(existing);

        assertThat(service.require(projectId, existing.getId())).isSameAs(existing);
        assertThatThrownBy(() -> service.require(TestIds.next(), existing.getId()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private WorkspaceEntity workspace(Long projectId, Long topicId) {
        WorkspaceEntity workspace = new WorkspaceEntity();
        workspace.setId(TestIds.next());
        workspace.setProjectId(projectId);
        workspace.setTopicId(topicId);
        return workspace;
    }
}
