package jsu.weizixuan.firstdream.module.auth.pojo.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("login_logs")
public class LoginLog implements Serializable {

    /**
     *  ID
     */
    @TableId(type = IdType.AUTO)
    private Long id;
    /**
     *  用户 ID
     */
    private Long userId;
    /**
     *  登录/注册使用的标识（手机号或邮箱）
     */
    private String identifier;
    /**
     *  渠道：PASSWORD/CODE/REGISTER
     */
    private String channel;
    /**
     *  客户端 IP
     */
    private String ip;
    /**
     *  客户端 UA
     */
    private String userAgent;
    /**
     *  结果：SUCCESS/FAILED
     */
    private String status;
    /**
     *  创建时间
     */
    private Instant createdAt;

    @TableField(exist = false)
    private static final long serialVersionUID = 1L;
}

