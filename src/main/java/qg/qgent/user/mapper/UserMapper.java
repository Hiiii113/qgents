package qg.qgent.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.user.entity.UserEntity;

@Mapper
public interface UserMapper extends BaseMapper<UserEntity> {

    default UserEntity selectByEmail(String email) {
        return selectOne(Wrappers.<UserEntity>lambdaQuery().eq(UserEntity::getEmail, email));
    }

    /**
     * 锁定用户行，用作该用户通知序号分配的跨实例串行化锚点。
     */
    UserEntity selectByIdForUpdate(@Param("userId") Long userId);
}
