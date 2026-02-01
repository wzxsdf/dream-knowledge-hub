package jsu.weizixuan.firstdream.module.knowpost.pojo.vo;

import java.util.List;

/**
 * 首页 Feed 分页响应。
 */
public record FeedPageResponse(
        /**
         * 当前页数据。
         */
        List<FeedItemResponse> items,
        /**
         * 当前页码。
         */
        int page,
        /**
         * 每页大小。
         */
        int size,
        /**
         * 是否有更多
         */
        boolean hasMore
) {}