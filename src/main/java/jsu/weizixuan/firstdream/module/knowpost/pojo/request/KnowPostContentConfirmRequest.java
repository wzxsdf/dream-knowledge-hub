package jsu.weizixuan.firstdream.module.knowpost.pojo.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 内容上传确认请求。
 */
public record KnowPostContentConfirmRequest(
        /**
         * 对象存储对象键。
         */
        @NotBlank String objectKey,
        /**
         * 对象存储对象 ETag。
         */
        @NotBlank String etag,
        /**
         * 对象存储对象大小。
         */
        @NotNull Long size,
        /**
         * 对象存储对象 SHA-256。
         */
        @NotBlank String sha256
) {}