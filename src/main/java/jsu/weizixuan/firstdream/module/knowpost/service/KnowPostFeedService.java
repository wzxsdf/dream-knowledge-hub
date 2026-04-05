package jsu.weizixuan.firstdream.module.knowpost.service;


import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.FeedPageResponse;

/**
 * 知识帖文Feed流业务接口
 * <p>定义Feed流查询的核心业务操作，采用三级缓存架构：</p>
 * <ol>
 *   <li>L1: Caffeine本地缓存</li>
 *   <li>L2: Redis页面缓存</li>
 *   <li>L3: Redis片段缓存（ids/item/count）</li>
 * </ol>
 *
 * <p><b>特性</b>：</p>
 * <ul>
 *   <li>支持用户维度状态实时计算（liked/faved）</li>
 *   <li>单航班机制防止缓存击穿</li>
 *   <li>热点检测自动延长TTL</li>
 *   <li>片段缓存自动修复</li>
 * </ul>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
public interface KnowPostFeedService {

    /**
     * 获取公开的首页Feed流
     * <p>查询公开且已发布的知识帖文，按发布时间倒序排列。</p>
     * <p>支持匿名访问，返回用户个性化状态。</p>
     *
     * @param page 页码（从1开始）
     * @param size 每页数量（1-50）
     * @param currentUserIdNullable 当前用户ID，可为null（表示匿名）
     * @return Feed页面响应，包含列表和分页信息
     */
    FeedPageResponse getPublicFeed(int page, int size, Long currentUserIdNullable);

    /**
     * 获取当前用户的已发布列表
     * <p>查询指定用户已发布的知识帖文，按置顶和发布时间排序。</p>
     * <p>需要登录认证，返回置顶状态。</p>
     *
     * @param userId 用户ID
     * @param page 页码（从1开始）
     * @param size 每页数量（1-50）
     * @return Feed页面响应，包含列表和分页信息
     */
    FeedPageResponse getMyPublished(long userId, int page, int size);
}