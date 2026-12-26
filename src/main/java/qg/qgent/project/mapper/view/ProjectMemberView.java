package qg.qgent.project.mapper.view;

import lombok.Data;

@Data
public class ProjectMemberView {
    private Long userId;
    private String displayName;
    private String email;
    private String avatarUrl;
    private String role;
}
