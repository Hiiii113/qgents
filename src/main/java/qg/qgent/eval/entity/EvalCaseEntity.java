package qg.qgent.eval.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.time.LocalDateTime;
import lombok.Data;

/**
 * 独立评测题目与版本定义（eval_cases）。
 */
@Data
@TableName("eval_cases")
public class EvalCaseEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    private String caseId;
    private String caseVersion;
    private String suite;
    private String description;
    private Integer timeoutSeconds;
    private Integer defaultRepeat;
    private String fixtureDigest;
    private String hiddenTestDigest;
    private String checksJson;
    private String definitionJson;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
