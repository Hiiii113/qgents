package qg.qgent.github.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.github.entity.GitHubInstallationStateEntity;

@Mapper
public interface GitHubInstallationStateMapper extends BaseMapper<GitHubInstallationStateEntity> {
    GitHubInstallationStateEntity selectByStateHashForUpdate(@Param("stateHash") byte[] stateHash);
}
