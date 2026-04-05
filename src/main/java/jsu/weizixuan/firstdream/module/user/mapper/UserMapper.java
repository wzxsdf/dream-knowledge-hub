package jsu.weizixuan.firstdream.module.user.mapper;

import jsu.weizixuan.firstdream.module.user.pojo.entity.User;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 用户数据访问Mapper接口
 *
 * @author 魏子轩
 * @description 针对表【users】的数据库操作Mapper
 * @createDate 2025-12-24 22:01:54
 * @Entity jsu.weizixuan.dream.user.domain.entity.Users
 */
@Mapper
public interface UserMapper {
    /**
     * 根据手机号查询用户
     */
    User findByPhone(@Param("phone") String phone);

    /**
     * 根据邮箱查询用户
     */
    User findByEmail(@Param("email") String email);

    /**
     * 检查手机号是否存在
     */
    boolean existsByPhone(@Param("phone") String phone);

    /**
     * 检查邮箱是否存在
     */
    boolean existsByEmail(@Param("email") String email);

    /**
     * 插入新用户（ID自动回填）
     */
    int insert(User user);

    /**
     * 根据ID查询用户
     */
    User findById(@Param("id") Long id);

    /**
     * 更新用户密码（只更新password_hash和updated_at）
     */
    void updatePassword(@Param("id") Long id, @Param("passwordHash") String passwordHash);

    /**
     * 更新用户个人资料（动态SQL，只更新非空字段）
     */
    void updateProfile(User user);

    /**
     * 检查知光号是否被其他用户占用（排除当前用户）
     */
    boolean existsByZgIdExceptId(@Param("zgId") String zgId, @Param("excludeId") Long excludeId);

    /**
     * 根据ID列表批量查询用户
     */
    List<User> listByIds(@Param("ids") List<Long> ids);
}
