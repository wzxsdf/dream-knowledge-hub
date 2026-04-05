package jsu.weizixuan.firstdream.module.knowpost.service;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Set;

/**
 * Feed缓存管理服务
 * <p>提供Feed流缓存的删除和双删功能，确保缓存与数据库的一致性。</p>
 *
 * <p><b>缓存双删原理</b>：</p>
 * <ol>
 *   <li>更新数据库前先删除缓存</li>
 *   <li>更新数据库</li>
 *   <li>延迟后再次删除缓存（覆盖延迟双写造成的脏数据）</li>
 * </ol>
 *
 * <p><b>延迟时间</b>：通常为200ms，大于主从复制延迟和并发读写时间差。</p>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class FeedCacheService {

    private final StringRedisTemplate redis;

    /**
     * 删除所有公共Feed缓存
     * <p>删除所有匹配feed:public:*模式的Redis键。</p>
     * <p>适用场景：</p>
     * <ul>
     *   <li>内容发布</li>
     *   <li>元数据更新</li>
     *   <li>置顶/可见性变更</li>
     * </ul>
     */
    public void deleteAllFeedCaches() {
        Set<String> keys = redis.keys("feed:public:*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    /**
     * 双删所有公共Feed缓存
     * <p>执行两次删除操作，中间延迟指定时间。</p>
     * <p>用途：防止并发场景下缓存双写产生的脏数据。</p>
     *
     * @param delayMillis 延迟时间（毫秒），最小50ms
     */
    public void doubleDeleteAll(long delayMillis) {
        deleteAllFeedCaches();
        try {
            Thread.sleep(Math.max(delayMillis, 50));
        } catch (InterruptedException ignored) {}
        deleteAllFeedCaches();
    }

    /**
     * 删除指定用户的个人Feed缓存
     * <p>删除所有匹配feed:mine:{userId}:*模式的Redis键。</p>
     * <p>适用场景：</p>
     * <ul>
     *   <li>用户发布新内容</li>
     *   <li>用户修改自己的内容</li>
     *   <li>用户删除内容</li>
     * </ul>
     *
     * @param userId 用户ID
     */
    public void deleteMyFeedCaches(long userId) {
        Set<String> keys = redis.keys("feed:mine:" + userId + ":*");
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    /**
     * 双删指定用户的个人Feed缓存
     * <p>执行两次删除操作，中间延迟指定时间。</p>
     *
     * @param userId 用户ID
     * @param delayMillis 延迟时间（毫秒），最小50ms
     */
    public void doubleDeleteMy(long userId, long delayMillis) {
        deleteMyFeedCaches(userId);
        try {
            Thread.sleep(Math.max(delayMillis, 50));
        } catch (InterruptedException ignored) {}
        deleteMyFeedCaches(userId);
    }
}