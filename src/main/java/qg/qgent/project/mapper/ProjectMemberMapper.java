package qg.qgent.project.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.chat.mapper.view.TopicMemberRow;
import qg.qgent.project.entity.ProjectMemberEntity;
import qg.qgent.project.mapper.view.ProjectMemberView;

import java.util.List;

/**
 * 项目成员数据访问（表 {@code project_members}，复合主键 {@code (project_id, user_id)}，不继承 {@code BaseMapper}）。
 */
@Mapper
public interface ProjectMemberMapper {
    int insert(ProjectMemberEntity member);

    long countAdmins(@Param("projectId") Long projectId);

    ProjectMemberEntity selectByProjectAndUser(
        @Param("projectId") Long projectId, @Param("userId") Long userId);

    ProjectMemberView selectMemberView(
        @Param("projectId") Long projectId, @Param("userId") Long userId);

    List<ProjectMemberView> selectMemberPage(
        @Param("projectId") Long projectId,
        @Param("anchor") Long anchor,
        @Param("limit") int limit);

    int updateRole(
        @Param("projectId") Long projectId,
        @Param("userId") Long userId,
        @Param("role") String role);

    int deleteByProjectAndUser(
        @Param("projectId") Long projectId, @Param("userId") Long userId);

    int deleteByProject(@Param("projectId") Long projectId);

    /**
     * 查询项目成员列表（含昵称、头像、邮箱），按加入时间排序（默认Topic成员来自项目成员）。
     */
    List<TopicMemberRow> selectMembers(@Param("projectId") Long projectId);

    /**
     * 统计项目成员数（用作群详情 memberCount）。
     */
    Long countMembers(@Param("projectId") Long projectId);
}
