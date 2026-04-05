package jsu.weizixuan.firstdream.module.user.service.impl;

import jsu.weizixuan.firstdream.exception.BusinessException;
import jsu.weizixuan.firstdream.exception.ErrorCode;
import jsu.weizixuan.firstdream.module.user.mapper.UserMapper;
import jsu.weizixuan.firstdream.module.user.pojo.entity.User;
import jsu.weizixuan.firstdream.module.user.pojo.request.ProfilePatchRequest;
import jsu.weizixuan.firstdream.module.user.pojo.vo.ProfileResponse;
import jsu.weizixuan.firstdream.module.user.service.ProfileService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 个人资料服务实现类
 */
@Service
@RequiredArgsConstructor
public class ProfileServiceImpl implements ProfileService {

    private final UserMapper userMapper;

    @Override
    @Transactional(readOnly = true)
    public Optional<User> getById(long userId) {
        return Optional.ofNullable(userMapper.findById(userId));
    }

    @Override
    @Transactional
    public ProfileResponse updateProfile(long userId, ProfilePatchRequest req) {
        User current = userMapper.findById(userId);

        // 验证用户是否存在
        if (current == null) {
            throw new BusinessException(ErrorCode.IDENTIFIER_NOT_FOUND, "用户不存在");
        }

        // 验证至少提供一个更新字段
        boolean hasAnyField = req.nickname() != null || req.bio() != null || req.gender() != null
                || req.birthday() != null || req.zgId() != null || req.school() != null
                || req.tagJson() != null;

        if (!hasAnyField) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "未提交任何更新字段");
        }

        // 如果更新知光号，验证全局唯一性（排除当前用户）
        if (req.zgId() != null && !req.zgId().isBlank()) {
            boolean exists = userMapper.existsByZgIdExceptId(req.zgId(), current.getId());
            if (exists) {
                throw new BusinessException(ErrorCode.ZGID_EXISTS);
            }
        }

        // 动态构建patch对象（只包含非空字段）
        User patch = buildPatchUser(req, current);
        // 执行更新（MyBatis动态SQL只更新非空字段）
        userMapper.updateProfile(patch);
        // 重新查询并返回
        User updated = userMapper.findById(userId);

        return toResponse(updated);
    }

    /**
     * 根据请求对象动态构建用户patch对象
     */
    private static User buildPatchUser(ProfilePatchRequest req, User current) {
        User patch = new User();
        patch.setId(current.getId());

        // 只设置非null字段，配合MyBatis动态SQL
        if (req.nickname() != null) {
            patch.setNickname(req.nickname().trim());
        }
        if (req.bio() != null) {
            patch.setBio(req.bio().trim());
        }
        if (req.gender() != null) {
            // 性别转大写存储
            patch.setGender(req.gender().trim().toUpperCase());
        }
        if (req.birthday() != null) {
            patch.setBirthday(req.birthday());
        }
        if (req.zgId() != null) {
            patch.setZgId(req.zgId().trim());
        }
        if (req.school() != null) {
            patch.setSchool(req.school().trim());
        }
        if (req.tagJson() != null) {
            patch.setTagsJson(req.tagJson());
        }
        return patch;
    }

    @Override
    @Transactional
    public ProfileResponse updateAvatar(long userId, String avatarUrl) {
        User current = userMapper.findById(userId);
        if (current == null) {
            throw new BusinessException(ErrorCode.IDENTIFIER_NOT_FOUND, "用户不存在");
        }

        // 构建只包含avatar字段的patch对象
        User patch = new User();
        patch.setId(userId);
        patch.setAvatar(avatarUrl);
        userMapper.updateProfile(patch);

        // 重新查询并返回
        User updated = userMapper.findById(userId);
        return toResponse(updated);
    }

    /**
     * 将用户实体转换为响应DTO
     */
    private ProfileResponse toResponse(User user) {
        return new ProfileResponse(
                user.getId(),
                user.getNickname(),
                user.getAvatar(),
                user.getBio(),
                user.getZgId(),
                user.getGender(),
                user.getBirthday(),
                user.getSchool(),
                user.getPhone(),
                user.getEmail(),
                user.getTagsJson()
        );
    }
}
