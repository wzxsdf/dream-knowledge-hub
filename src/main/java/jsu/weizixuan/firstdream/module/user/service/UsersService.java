package jsu.weizixuan.firstdream.module.user.service;

import com.baomidou.mybatisplus.extension.service.IService;
import jsu.weizixuan.firstdream.module.user.pojo.entity.User;

import java.util.Optional;

/**
* @author 魏子轩
* @description 针对表【users】的数据库操作Service
* @createDate 2025-12-24 22:01:54
*/
public interface UsersService {
    Optional<User> findByPhone(String phone);

    Optional<User> findByEmail(String email);

    Optional<User> findById(long id);

    boolean existsByPhone(String phone);

    boolean existsByEmail(String email);

    User createUser(User user);

    void updatePassword(User user);
}
