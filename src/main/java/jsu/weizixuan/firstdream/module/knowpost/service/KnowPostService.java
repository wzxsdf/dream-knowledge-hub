package jsu.weizixuan.firstdream.module.knowpost.service;


import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.KnowPostDetailResponse;

import java.util.List;

/**
 * 知识帖文业务接口
 * <p>定义知识帖文的核心业务操作，包括：</p>
 * <ul>
 *   <li>草稿管理（创建、更新、删除）</li>
 *   <li>内容管理（确认、发布）</li>
 *   <li>元数据管理（标题、标签、权限）</li>
 *   <li>查询（详情、权限验证）</li>
 * </ul>
 *
 * <p><b>设计原则</b>：</p>
 * <ul>
 *   <li>使用雪花算法生成分布式ID</li>
 *   <li>采用缓存双删策略保证一致性</li>
 *   <li>支持软删除机制</li>
 *   <li>多级缓存优化查询性能</li>
 * </ul>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
public interface KnowPostService {

    long createDraft(long creatorId);

    void confirmContent(long creatorId, long id, String objectKey, String etag, Long size, String sha256);

    void updateMetadata(long creatorId, long id, String title, Long tagId, List<String> tags, List<String> imgUrls, String visible, Boolean isTop, String description);

    void publish(long creatorId, long id);

    void updateTop(long creatorId, long id, boolean isTop);

    void updateVisibility(long creatorId, long id, String visible);

    void delete(long creatorId, long id);

    KnowPostDetailResponse getDetail(long id, Long currentUserIdNullable);
}