package jsu.weizixuan.firstdream.exception;

import lombok.Getter;

/**
 * @Title: UserException
 * @Author 魏子轩
 * @Package jsu.weizixuan.dream.exception
 * @Date 2025/12/25 22:23
 * @description: 用户异常（登录注册等）
 */
@Getter
public class UserException extends RuntimeException {
    private final ErrorCode errorCode;

    public UserException(ErrorCode errorCode) {
      super(errorCode.getDefaultMessage());
      this.errorCode = errorCode;
    }

    public UserException(ErrorCode errorCode, String message) {
      super(message);
      this.errorCode = errorCode;
    }

}
