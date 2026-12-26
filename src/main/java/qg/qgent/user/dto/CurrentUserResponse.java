package qg.qgent.user.dto;

import qg.qgent.project.dto.ProjectResponse;

import java.util.List;

public record CurrentUserResponse(UserResponse user, List<ProjectResponse> projects) {
}
