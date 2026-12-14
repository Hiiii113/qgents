package qg.qgent.eval.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 独立评测批次与实验配置（eval_batches）。
 */
@Data
@TableName("eval_batches")
public class EvalBatchEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    private String batchId;
    private String experimentName;
    private String experimentNotes;
    private String status;
    private String suiteFilter;
    private String caseFilter;
    private String codeVersion;
    private Boolean codeDirty;
    private String promptVersion;
    private String toolVersion;
    private String model;
    private String profileName;
    private String baseUrl;
    private String currency;
    private String configJson;
    private String baselineBatchId;
    private String baselineSelectionMode;
    private String baselineReason;
    private Integer totalAttempts;
    private Integer passedAttempts;
    private Integer failedAttempts;
    private Integer timedOutAttempts;
    private Integer erroredAttempts;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private String reportDir;
}
