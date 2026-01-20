package jsu.weizixuan.firstdream.module.auth.pojo.vo;

/**
 * 认证响应。
 * <p>
 * 登录/注册成功后返回：包含用户信息与令牌信息的组合结果。
 */
public record AuthResponse(
        /**
         * 用户信息
         */
        AuthUserResponse user,
        /**
         * 令牌信息
         */
        TokenResponse token
) {
}
