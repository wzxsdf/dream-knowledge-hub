package jsu.weizixuan.firstdream.module.knowpost.pojo.request;

import jakarta.validation.constraints.NotBlank;

public record DescriptionSuggestRequest(
        @NotBlank(message = "content 不能为空") String content
) {}