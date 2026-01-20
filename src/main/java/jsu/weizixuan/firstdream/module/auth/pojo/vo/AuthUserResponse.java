package jsu.weizixuan.firstdream.module.auth.pojo.vo;

import java.time.LocalDate;

/**
 * 认证用户响应。
 * <p>
 * 面向客户端展示的基础用户信息，供“我是谁”与首页显示使用。
 */
public record AuthUserResponse(
        /**
         * 用户 ID
         */
        Long id,
        /**
         * 昵称
         */
        String nickname,
        /**
         * 头像
         */
        String avatar,
        /**
         * 手机号
         */
        String phone,
        /**
         * 知光号
         */
        String zhId,
        /**
         * 生日
         */
        LocalDate birthday,
        /**
         * 学校
         */
        String school,
        /**
         * 个性签名
         */
        String bio,
        /**
         * 性别
         */
        String gender,
        /**
         * 标签
         */
        String tagJson
) {
}
