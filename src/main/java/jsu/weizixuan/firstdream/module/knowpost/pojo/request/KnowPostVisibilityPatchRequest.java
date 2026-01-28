package jsu.weizixuan.firstdream.module.knowpost.pojo.request;

import jakarta.validation.constraints.NotBlank;

/**
 * 修改可见性请求。
 */
public record KnowPostVisibilityPatchRequest(
        /**
         * 可见性。
         */
        @NotBlank String visible
) {}