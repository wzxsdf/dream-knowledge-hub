package jsu.weizixuan.firstdream.module.knowpost.pojo.request;

import jakarta.validation.constraints.NotNull;

/**
 * 置顶请求。
 */
public record KnowPostTopPatchRequest(
        /**
         * 是否置顶
         */
        @NotNull Boolean isTop
) {}