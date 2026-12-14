package qg.qgent.eval.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 独立评测单次尝试的自足结果行（eval_attempts），读取主要指标无需关联其他表。
 */
@Data
@TableName("eval_attempts")
public class EvalAttemptEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    private String batchId;
    private String experimentName;
    private String caseId;
    private String caseVersion;
    private String suite;
    private Integer attemptNo;
    private String model;
    private String codeVersion;
    private String promptVersion;
    private String toolVersion;
    private Long rootRunId;
    private String rootRunIdsJson;
    private String runStatus;
    private String verdict;
    private String failureCategory;
    private String failureSummary;
    private String finalResponse;
    private Integer criteriaPassed;
    private Integer criteriaFailed;
    private Integer criteriaNotRun;
    private Integer criteriaTotal;
    private BigDecimal criteriaPassRate;
    private String criteriaJson;
    private String evidenceJson;
    private String evidencePath;
    private Long wallClockMs;
    private Long ttftMs;
    private Long modelTimeMs;
    private Long toolTimeMs;
    private Integer rounds;
    private Long promptTokens;
    private Long completionTokens;
    private Long reasoningTokens;
    private Long cachedTokens;
    private BigDecimal cacheHitRate;
    private BigDecimal estimatedCost;
    private String currency;
    private Integer toolCalls;
    private Integer toolSucceeded;
    private Integer toolFailed;
    private Integer toolUndetermined;
    private BigDecimal toolSuccessRate;
    private String toolStatsJson;
    private LocalDateTime createdAt;
}
