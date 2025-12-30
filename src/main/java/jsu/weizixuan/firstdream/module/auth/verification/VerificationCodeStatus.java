package jsu.weizixuan.firstdream.module.auth.verification;

public enum VerificationCodeStatus {
    /**
     * 验证码校验成功
     */
    SUCCESS,
    /**
     * 验证码不存在
     */
    NOT_FOUND,
    /**
     * 验证码已过期
     */
    EXPIRED,
    /**
     * 验证码不匹配
     */
    MISMATCH,
    /**
     * 验证码尝试次数过多
     */
    TOO_MANY_ATTEMPTS
}

