package qg.qgent.project.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class ProjectCreateRequest {
    @NotBlank
    @Size(max = 255)
    private String name;

    @Size(max = 16000)
    private String description;
}
