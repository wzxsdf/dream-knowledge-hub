package jsu.weizixuan.firstdream.module.user.mapper;


import jsu.weizixuan.firstdream.module.user.pojo.entity.User;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
* @author 魏子轩
* @description 针对表【users】的数据库操作Mapper
* @createDate 2025-12-24 22:01:54
* @Entity jsu.weizixuan.dream.user.domain.entity.Users
*/
@Mapper
public interface UserMapper {
    User findByPhone(@Param("phone") String phone);

    User findByEmail(@Param("email") String email);

    boolean existsByPhone(@Param("phone") String phone);

    boolean existsByEmail(@Param("email") String email);

    int insert(User user);

    User findById(@Param("id") Long id);

    void updatePassword(@Param("id") Long id, @Param("passwordHash") String passwordHash);

    void updateProfile(User user);

    boolean existsByZgIdExceptId(@Param("zgId") String zgId, @Param("excludeId") Long excludeId);

    List<User> listByIds(@Param("ids") List<Long> ids);
}




