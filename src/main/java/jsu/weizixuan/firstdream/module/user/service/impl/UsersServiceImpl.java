package jsu.weizixuan.firstdream.module.user.service.impl;

import jsu.weizixuan.firstdream.module.user.mapper.UserMapper;
import jsu.weizixuan.firstdream.module.user.pojo.entity.User;
import jsu.weizixuan.firstdream.module.user.service.UsersService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

/**
 * 用户服务实现类
 *
 * @author 魏子轩
 * @description 针对表【users】的数据库操作Service实现
 * @createDate 2025-12-24 22:01:54
 */
@Service
@Primary
@RequiredArgsConstructor
public class UsersServiceImpl implements UsersService {

    private final UserMapper userMapper;

    @Override
    @Transactional(readOnly = true)
    public Optional<User> findByPhone(String phone) {
        return Optional.ofNullable(userMapper.findByPhone(phone));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<User> findByEmail(String email) {
        return Optional.ofNullable(userMapper.findByEmail(email));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<User> findById(long id) {
        return Optional.ofNullable(userMapper.findById(id));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean existsByPhone(String phone) {
        return userMapper.existsByPhone(phone);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean existsByEmail(String email) {
        return userMapper.existsByEmail(email);
    }

    @Override
    @Transactional
    public User createUser(User user) {
        // 设置创建和更新时间
        Instant now = Instant.now();
        user.setCreatedAt(now);
        user.setUpdatedAt(now);
        // 插入用户，MyBatis自动回填ID
        userMapper.insert(user);
        return user;
    }

    @Override
    @Transactional
    public void updatePassword(User user) {
        // 更新修改时间
        user.setUpdatedAt(Instant.now());
        // 只更新password_hash和updated_at字段
        userMapper.updatePassword(user.getId(), user.getPasswordHash());
    }
}
