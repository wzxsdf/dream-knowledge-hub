package jsu.weizixuan.firstdream.module.knowpost.pojo.request;

import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 帖子元数据更新请求（部分字段可选）。
 */
public record KnowPostPatchRequest(
        /**
         * 标题。
         */
        String title,
        /**
         * 标签 ID。
         */
        Long tagId,
        /**
         * 标签列表。
         */
        @Size(max = 20) List<String> tags,
        /**
         * 图片 URL 列表。
         */
        @Size(max = 20) List<String> imgUrls,

        /**
         * 可见性。
         */
        String visible,
        /**
         * 是否置顶。
         */
        Boolean isTop,
        /**
         * 描述。
         */
        String description
) {}