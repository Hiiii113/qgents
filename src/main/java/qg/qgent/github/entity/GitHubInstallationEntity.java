package qg.qgent.github.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 项目关联的 GitHub App 安装。
 */
@Data
@TableName("github_installations")
public class GitHubInstallationEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    private Long projectId;
    private Long providerInstallationId;
    private String accountLogin;
    private String accountType;
    private Boolean suspended;
}
