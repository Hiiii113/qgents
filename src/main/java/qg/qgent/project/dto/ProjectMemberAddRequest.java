package qg.qgent.project.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record ProjectMemberAddRequest(
    @NotBlank
    @Email
    @Size(max = 320)
    String email,

    String role) {
}
