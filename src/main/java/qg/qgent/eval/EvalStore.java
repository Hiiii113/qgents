package qg.qgent.eval;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import qg.qgent.eval.entity.EvalAttemptEntity;
import qg.qgent.eval.entity.EvalBatchEntity;
import qg.qgent.eval.entity.EvalCaseEntity;
import qg.qgent.eval.mapper.EvalAttemptMapper;
import qg.qgent.eval.mapper.EvalBatchMapper;
import qg.qgent.eval.mapper.EvalCaseMapper;

/**
 * 独立评测库持久化服务：封装题目版本、批次与单次尝试结果的写入与历史查询。
 */
@Service
@RequiredArgsConstructor
public class EvalStore {

    private final EvalCaseMapper caseMapper;
    private final EvalBatchMapper batchMapper;
    private final EvalAttemptMapper attemptMapper;

    public void upsertCase(EvalCaseVersioner.CaseSnapshot snapshot) {
        EvalCaseEntity entity = new EvalCaseEntity();
        entity.setCaseId(snapshot.caseId());
        entity.setCaseVersion(snapshot.caseVersion());
        entity.setSuite(snapshot.suite());
        entity.setDescription(snapshot.description());
        entity.setTimeoutSeconds(snapshot.timeoutSeconds());
        entity.setDefaultRepeat(snapshot.defaultRepeat());
        entity.setFixtureDigest(snapshot.fixtureDigest());
        entity.setHiddenTestDigest(snapshot.hiddenTestDigest());
        entity.setChecksJson(snapshot.checksJson());
        entity.setDefinitionJson(snapshot.definitionJson());
        caseMapper.upsert(entity);
    }

    public EvalCaseEntity findCase(String caseId, String caseVersion) {
        return caseMapper.selectOne(
            Wrappers.<EvalCaseEntity>lambdaQuery()
                .eq(EvalCaseEntity::getCaseId, caseId)
                .eq(EvalCaseEntity::getCaseVersion, caseVersion));
    }

    public void startBatch(EvalBatchEntity batch) {
        batchMapper.insert(batch);
    }

    public void finishBatch(EvalBatchEntity batch) {
        batchMapper.updateById(batch);
    }

    public void saveAttempt(EvalAttemptEntity attempt) {
        attemptMapper.insert(attempt);
    }

    public EvalBatchEntity findBatch(String batchId) {
        return batchMapper.selectOne(
            Wrappers.<EvalBatchEntity>lambdaQuery().eq(EvalBatchEntity::getBatchId, batchId));
    }

    public List<EvalBatchEntity> findCompletedBatchesExcluding(String excludeBatchId) {
        var query =
            Wrappers.<EvalBatchEntity>lambdaQuery()
                .eq(EvalBatchEntity::getStatus, "COMPLETED")
                .orderByDesc(EvalBatchEntity::getFinishedAt)
                .orderByDesc(EvalBatchEntity::getId);
        if (excludeBatchId != null && !excludeBatchId.isBlank()) {
            query.ne(EvalBatchEntity::getBatchId, excludeBatchId);
        }
        return batchMapper.selectList(query);
    }

    public List<EvalAttemptEntity> findAttemptsByBatch(String batchId) {
        return attemptMapper.selectList(
            Wrappers.<EvalAttemptEntity>lambdaQuery()
                .eq(EvalAttemptEntity::getBatchId, batchId)
                .orderByAsc(EvalAttemptEntity::getCaseId)
                .orderByAsc(EvalAttemptEntity::getAttemptNo));
    }

    public EvalAttemptEntity findAttempt(String batchId, String caseId, int attemptNo) {
        return attemptMapper.selectOne(
            Wrappers.<EvalAttemptEntity>lambdaQuery()
                .eq(EvalAttemptEntity::getBatchId, batchId)
                .eq(EvalAttemptEntity::getCaseId, caseId)
                .eq(EvalAttemptEntity::getAttemptNo, attemptNo));
    }
}
