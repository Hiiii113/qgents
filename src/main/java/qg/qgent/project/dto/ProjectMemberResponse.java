package qg.qgent.project.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProjectMemberResponse {
    private String userId;
    private String displayName;
    private String email;
    private String avatarUrl;
    private String role;
}
