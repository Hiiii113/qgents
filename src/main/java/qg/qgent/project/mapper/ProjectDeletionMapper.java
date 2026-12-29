package qg.qgent.project.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ProjectDeletionMapper {
    int deleteNotifications(@Param("projectId") Long projectId);

    int deleteReadStates(@Param("projectId") Long projectId);

    int deleteTopicPreferences(@Param("projectId") Long projectId);

    int clearMessageReplies(@Param("projectId") Long projectId);

    int deleteMessages(@Param("projectId") Long projectId);
}
