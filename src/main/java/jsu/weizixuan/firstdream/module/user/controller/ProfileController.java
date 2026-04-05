package jsu.weizixuan.firstdream.module.user.controller;


import jakarta.validation.Valid;
import jsu.weizixuan.firstdream.module.auth.service.JwtService;
import jsu.weizixuan.firstdream.module.storage.service.OssStorageService;
import jsu.weizixuan.firstdream.module.user.pojo.request.ProfilePatchRequest;
import jsu.weizixuan.firstdream.module.user.pojo.vo.ProfileResponse;
import jsu.weizixuan.firstdream.module.user.service.ProfileService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * 个人资料 API 控制器
 * <p>
 * 提供用户个人资料管理接口，包括资料更新和头像上传。
 */
@RestController
@RequestMapping("/api/v1/profile")
@Validated
@RequiredArgsConstructor
public class ProfileController {

    private final ProfileService profileService;
    private final JwtService jwtService;
    private final OssStorageService ossStorageService;

    /**
     * 更新用户信息（PATCH局部更新）
     *
     * @param jwt     当前请求绑定的JWT令牌
     * @param request 更新请求对象（所有字段可选）
     * @return 更新后的用户信息
     */
    @PatchMapping
    public ProfileResponse patch(@AuthenticationPrincipal Jwt jwt,
                                 @Valid @RequestBody ProfilePatchRequest request) {
        // 从JWT中提取用户ID，确保只能修改自己的资料
        long userId = jwtService.extractUserId(jwt);
        return profileService.updateProfile(userId, request);
    }

    /**
     * 上传用户头像
     *
     * @param jwt  当前请求绑定的JWT令牌
     * @param file 上传的文件（multipart/form-data）
     * @return 更新后的用户信息
     */
    @PostMapping("/avatar")
    public ProfileResponse uploadAvatar(@AuthenticationPrincipal Jwt jwt,
                                        @RequestPart("file") MultipartFile file) {
        long userId = jwtService.extractUserId(jwt);
        // 上传文件到OSS并获取公开访问URL
        String url = ossStorageService.uploadAvatar(userId, file);
        return profileService.updateAvatar(userId, url);
    }
}
