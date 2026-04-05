package jsu.weizixuan.firstdream.module.user.pojo.vo;

import java.time.LocalDate;

/**
 * 个人资料响应DTO
 */
public record ProfileResponse(
        /** 用户ID */
        Long id,
        /** 昵称 */
        String nickname,
        /** 头像 */
        String avatar,
        /** 个性签名 */
        String bio,
        /** 知光号 */
        String zgId,
        /** 性别 */
        String gender,
        /** 生日 */
        LocalDate birthday,
        /** 学校 */
        String school,
        /** 手机号（可能脱敏） */
        String phone,
        /** 邮箱（可能脱敏） */
        String email,
        /** 标签JSON */
        String tagJson
) {
}
