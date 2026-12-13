package qg.qgent.eval.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import qg.qgent.eval.entity.EvalCaseEntity;

@Mapper
public interface EvalCaseMapper extends BaseMapper<EvalCaseEntity> {

    /**
     * 按 (case_id, case_version) 幂等写入或刷新题目描述。
     */
    void upsert(EvalCaseEntity entity);
}
