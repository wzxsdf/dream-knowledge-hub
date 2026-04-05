package jsu.weizixuan.firstdream.module.user.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.io.Serializable;
import java.time.Instant;
import java.time.LocalDate;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 用户实体类
 *
 * @TableName users
 */
@TableName(value ="users")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class User implements Serializable {
    /**
     * 主键ID
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 手机号（登录用，全局唯一）
     */
    private String phone;

    /**
     * 邮箱（登录用，全局唯一）
     */
    private String email;

    /**
     * 密码哈希（BCrypt加密，可选）
     */
    private String passwordHash;

    /**
     * 昵称
     */
    private String nickname;

    /**
     * 头像URL
     */
    private String avatar;

    /**
     * 个性签名
     */
    private String bio;

    /**
     * 知光号（全局唯一标识符，用于@提及）
     */
    private String zgId;

    /**
     * 性别（MALE/FEMALE/OTHER/UNKNOWN）
     */
    private String gender;

    /**
     * 生日
     */
    private LocalDate birthday;

    /**
     * 学校
     */
    private String school;

    /**
     * 用户标签（JSON数组格式）
     */
    private String tagsJson;

    /**
     * 创建时间
     */
    private Instant createdAt;

    /**
     * 更新时间
     */
    private Instant updatedAt;

    @TableField(exist = false)
    private static final long serialVersionUID = 1L;

}
