package jsu.weizixuan.firstdream.module.user.service;



import jsu.weizixuan.firstdream.module.user.pojo.entity.User;
import jsu.weizixuan.firstdream.module.user.pojo.request.ProfilePatchRequest;
import jsu.weizixuan.firstdream.module.user.pojo.vo.ProfileResponse;

import java.util.Optional;

/**
 * 个人资料业务接口。
 */
public interface ProfileService {

    Optional<User> getById(long userId);

    ProfileResponse updateProfile(long userId, ProfilePatchRequest req);

    ProfileResponse updateAvatar(long userId, String avatarUrl);
}