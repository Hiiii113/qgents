package qg.qgent.github.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.github.entity.GitHubInstallationEntity;

@Mapper
public interface GitHubInstallationMapper extends BaseMapper<GitHubInstallationEntity> {
    GitHubInstallationEntity selectByProviderIdForUpdate(@Param("providerId") long providerId);

    GitHubInstallationEntity selectByIdForUpdate(@Param("id") Long id);
}
