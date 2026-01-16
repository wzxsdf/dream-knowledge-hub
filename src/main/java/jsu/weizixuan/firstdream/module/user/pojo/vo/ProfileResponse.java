package jsu.weizixuan.firstdream.module.user.pojo.vo;

import java.time.LocalDate;

public record ProfileResponse(
        /**
         * 用户ID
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
         * 个性签名
         */
        String bio,
        /**
         * 知光号
         */
        String zgId,
        /**
         * 性别
         */
        String gender,
        /**
         * 生日
         */
        LocalDate birthday,
        /**
         * 学校
         */
        String school,
        /**
         * 电话
         */
        String phone,
        /**
         * 邮件
         */
        String email,
        /**
         * 标签
         */
        String tagJson
) {}