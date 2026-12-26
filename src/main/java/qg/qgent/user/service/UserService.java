package qg.qgent.user.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import qg.qgent.attachment.storage.AvatarStorageService;
import qg.qgent.common.web.ApiException;
import qg.qgent.project.dto.ProjectResponse;
import qg.qgent.project.mapper.ProjectMapper;
import qg.qgent.project.service.ProjectViews;
import qg.qgent.user.dto.CurrentUserResponse;
import qg.qgent.user.dto.UserResponse;
import qg.qgent.user.dto.UserUpdateRequest;
import qg.qgent.user.entity.UserEntity;
import qg.qgent.user.mapper.UserMapper;

import java.util.List;

/**
 * 当前账户资料：账户摘要、昵称和头像修改。
 */
@Service
@RequiredArgsConstructor
public class UserService {

    private final UserMapper userMapper;
    private final ProjectMapper projectMapper;
    private final AvatarStorageService avatarStorage;

    public CurrentUserResponse me(Long userId) {
        return new CurrentUserResponse(view(requireUser(userId)), projects(userId));
    }

    /**
     * 修改昵称或清空头像；头像只能通过上传确认接口设置，这里拒绝外链地址。
     */
    @Transactional
    public UserResponse updateMe(Long userId, UserUpdateRequest input) {
        if (input.getDisplayName() == null && input.getAvatarUrl() == null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "至少提供一个修改字段");
        }
        String name = input.getDisplayName() == null ? null : input.getDisplayName().trim();
        if (name != null && name.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ARGUMENT", "昵称不能为空");
        }
        String avatar = input.getAvatarUrl() == null ? null : input.getAvatarUrl().trim();
        if (avatar != null && !avatar.isEmpty()) {
            throw new ApiException(
                HttpStatus.BAD_REQUEST, "AVATAR_URL_NOT_ALLOWED", "头像只能通过头像上传接口设置");
        }
        String previousAvatar = avatar == null ? null : requireUser(userId).getAvatarUrl();
        userMapper.update(
            null,
            Wrappers.<UserEntity>lambdaUpdate()
                .set(name != null, UserEntity::getDisplayName, name)
                .set(
                    avatar != null,
                    UserEntity::getAvatarUrl,
                    avatar == null || avatar.isEmpty() ? null : avatar)
                .eq(UserEntity::getId, userId));
        if (avatar != null) {
            avatarStorage.deleteReplacedAfterCommit("avatars", userId, previousAvatar, null);
        }
        return view(requireUser(userId));
    }

    private UserEntity requireUser(Long userId) {
        UserEntity user = userMapper.selectById(userId);
        if (user == null) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "用户不存在");
        }
        return user;
    }

    private List<ProjectResponse> projects(Long userId) {
        return projectMapper.selectAccessibleByUser(userId).stream()
            .map(ProjectViews::response)
            .toList();
    }

    private UserResponse view(UserEntity user) {
        return new UserResponse(
            user.getId().toString(),
            user.getEmail(),
            user.getDisplayName(),
            user.getAvatarUrl());
    }
}
