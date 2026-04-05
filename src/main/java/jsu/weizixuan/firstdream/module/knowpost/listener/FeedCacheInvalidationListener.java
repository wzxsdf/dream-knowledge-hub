package jsu.weizixuan.firstdream.module.knowpost.listener;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;

import jsu.weizixuan.firstdream.module.counter.event.CounterEvent;
import jsu.weizixuan.firstdream.module.counter.service.UserCounterService;
import jsu.weizixuan.firstdream.module.knowpost.mapper.KnowPostMapper;
import jsu.weizixuan.firstdream.module.knowpost.pojo.entity.KnowPost;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.FeedItemResponse;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.FeedPageResponse;
import jsu.weizixuan.firstdream.module.knowpost.service.FeedCacheService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;


/**
 * Feed缓存失效监听器
 * <p>监听计数器变更事件（点赞、收藏），实时更新Feed流缓存。</p>
 *
 * <p><b>核心职责</b>：</p>
 * <ol>
 *   <li>监听CounterEvent事件</li>
 *   <li>更新计数缓存（feed:count:{id}）</li>
 *   <li>更新本地缓存（feedPublicCache）</li>
 *   <li>更新Redis页面缓存</li>
 *   <li>更新用户统计数据</li>
 * </ol>
 *
 * <p><b>设计要点</b>：</p>
 * <ul>
 *   <li>使用反向索引快速定位受影响的页面</li>
 *   <li>保留原TTL避免缓存重置</li>
 *   <li>异步处理失败不影响主流程</li>
 * </ul>
 *
 * @author FirstDream Team
 * @since 1.0.0
 */
@Component
public class FeedCacheInvalidationListener {

    private final FeedCacheService feedCacheService;
    private final Cache<String, FeedPageResponse> feedPublicCache;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final UserCounterService userCounterService;
    private final KnowPostMapper knowPostMapper;

    public FeedCacheInvalidationListener(FeedCacheService feedCacheService,
                                         @Qualifier("feedPublicCache") Cache<String, FeedPageResponse> feedPublicCache,
                                         StringRedisTemplate redis,
                                         ObjectMapper objectMapper,
                                         UserCounterService userCounterService,
                                         KnowPostMapper knowPostMapper) {
        this.feedCacheService = feedCacheService;
        this.feedPublicCache = feedPublicCache;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.userCounterService = userCounterService;
        this.knowPostMapper = knowPostMapper;
    }

    /**
     * 处理计数器变更事件
     * <p>当用户点赞或收藏知识帖文时触发，实时更新各级缓存。</p>
     *
     * <p><b>执行流程</b>：</p>
     * <ol>
     *   <li>过滤事件类型（仅处理knowpost的like/fav事件）</li>
     *   <li>更新用户统计数据（获赞数/获收藏数）</li>
     *   <li>更新计数缓存（feed:count:{id}）</li>
     *   <li>查找受影响的页面（通过反向索引）</li>
     *   <li>更新本地缓存和Redis页面缓存</li>
     * </ol>
     *
     * @param event 计数器变更事件，包含实体类型、实体ID、度量指标和变更值
     */
    @EventListener
    public void onCounterChanged(CounterEvent event) {
        if (!"knowpost".equals(event.getEntityType())) return;
        String metric = event.getMetric();
        if ("like".equals(metric) || "fav".equals(metric)) {
            String eid = event.getEntityId();
            int delta = event.getDelta();
            try {
                KnowPost post = knowPostMapper.findById(Long.valueOf(eid));
                if (post != null && post.getCreatorId() != null) {
                    long owner = post.getCreatorId();
                    if ("like".equals(metric)) userCounterService.incrementLikesReceived(owner, delta);
                    if ("fav".equals(metric)) userCounterService.incrementFavsReceived(owner, delta);
                }
            } catch (Exception ignored) {}
            updateCountCache(eid, metric, delta);
            long hourSlot = System.currentTimeMillis() / 3600000L;
            java.util.Set<String> keys = new java.util.LinkedHashSet<>();
            java.util.Set<String> cur = redis.opsForSet().members("feed:public:index:" + eid + ":" + hourSlot);
            if (cur != null) keys.addAll(cur);
            java.util.Set<String> prev = redis.opsForSet().members("feed:public:index:" + eid + ":" + (hourSlot - 1));
            if (prev != null) keys.addAll(prev);
            if (keys == null || keys.isEmpty()) return;
            for (String key : keys) {
                FeedPageResponse local = feedPublicCache.getIfPresent(key);
                if (local != null) {
                    FeedPageResponse updatedLocal = adjustPageCounts(local, eid, metric, delta, true);
                    feedPublicCache.put(key, updatedLocal);
                }
                String cached = redis.opsForValue().get(key);
                if (cached != null) {
                    try {
                        FeedPageResponse resp = objectMapper.readValue(cached, FeedPageResponse.class);
                        FeedPageResponse updated = adjustPageCounts(resp, eid, metric, delta, false);
                        writePageJsonKeepingTtl(key, updated);
                    } catch (Exception ignored) {}
                } else {
                    redis.opsForSet().remove("feed:public:index:" + eid + ":" + hourSlot, key);
                }
            }
        }
    }
    /**
     * 更新计数缓存
     * <p>直接更新Redis中的计数缓存，并保留原有TTL。</p>
     *
     * @param eid 实体ID（知识帖文ID）
     * @param metric 度量指标（like或fav）
     * @param delta 变更值，可为正（增加）或负（减少）
     */
    private void updateCountCache(String eid, String metric, int delta) {
        String cntKey = "feed:count:" + eid;
        String cntJson = redis.opsForValue().get(cntKey);
        java.util.Map<String, Long> cm = null;
        if (cntJson != null) {
            try { cm = objectMapper.readValue(cntJson, new com.fasterxml.jackson.core.type.TypeReference<java.util.Map<String, Long>>(){}); } catch (Exception ignored) {}
        }
        if (cm == null) cm = new java.util.LinkedHashMap<>();
        Long like = cm.getOrDefault("like", 0L);
        Long fav = cm.getOrDefault("fav", 0L);
        if ("like".equals(metric)) like = Math.max(0L, like + delta);
        if ("fav".equals(metric)) fav = Math.max(0L, fav + delta);
        cm.put("like", like);
        cm.put("fav", fav);
        try {
            String j = objectMapper.writeValueAsString(cm);
            Long ttl = redis.getExpire(cntKey);
            if (ttl != null && ttl > 0) redis.opsForValue().set(cntKey, j, java.time.Duration.ofSeconds(ttl)); else redis.opsForValue().set(cntKey, j);
        } catch (Exception ignored) {}
    }

    /**
     * 调整页面计数
     * <p>更新Feed页面中特定条目的计数，并可选地保留用户状态。</p>
     *
     * @param page Feed页面响应对象
     * @param eid 实体ID（知识帖文ID）
     * @param metric 度量指标（like或fav）
     * @param delta 变更值
     * @param preserveUserFlags 是否保留用户维度状态（liked/faved）
     * @return 更新后的Feed页面响应对象
     */
    private FeedPageResponse adjustPageCounts(FeedPageResponse page, String eid, String metric, int delta, boolean preserveUserFlags) {
       List<FeedItemResponse> items = new ArrayList<>(page.items().size());
        for (FeedItemResponse it : page.items()) {
                if (eid.equals(it.id())) {
                    Long like = it.likeCount();
                    Long fav = it.favoriteCount();
                    if ("like".equals(metric)) like = Math.max(0L, (like == null ? 0L : like) + delta);
                    if ("fav".equals(metric)) fav = Math.max(0L, (fav == null ? 0L : fav) + delta);
                    Boolean liked = preserveUserFlags ? it.liked() : null;
                    Boolean faved = preserveUserFlags ? it.faved() : null;
                    it = new FeedItemResponse(it.id(), it.title(), it.description(), it.coverImage(), it.tags(), it.authorAvatar(), it.authorNickname(), it.tagJson(), like, fav, liked, faved, it.isTop());
                }
                items.add(it);
            }
        return new FeedPageResponse(items, page.page(), page.size(), page.hasMore());
    }

    /**
     * 写入页面JSON并保留TTL
     * <p>将更新后的页面数据写回Redis，同时保留原有的过期时间。</p>
     * <p>这样做可以避免热门页面的缓存被重置TTL。</p>
     *
     * @param key Redis缓存键
     * @param page 更新后的Feed页面数据
     */
    private void writePageJsonKeepingTtl(String key, FeedPageResponse page) {
        try {
            String json = objectMapper.writeValueAsString(page);
            Long ttl = redis.getExpire(key);
            if (ttl != null && ttl > 0) {
                redis.opsForValue().set(key, json, java.time.Duration.ofSeconds(ttl));
            } else {
                redis.opsForValue().set(key, json);
            }
        } catch (Exception ignored) {}
    }
}
