package qg.qgent.attachment.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import qg.qgent.attachment.entity.AttachmentEntity;

@Mapper
public interface AttachmentMapper extends BaseMapper<AttachmentEntity> {
    AttachmentEntity selectByIdForUpdate(@Param("id") Long id);
}
