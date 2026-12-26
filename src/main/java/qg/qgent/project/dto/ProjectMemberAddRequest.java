package qg.qgent.project.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class ProjectMemberAddRequest {
    @NotBlank
    @Email
    @Size(max = 320)
    private String email;

    private String role;
}
