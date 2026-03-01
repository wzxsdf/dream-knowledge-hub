package jsu.weizixuan.firstdream.module.knowpost.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.Resource;
import jsu.weizixuan.firstdream.exception.BusinessException;
import jsu.weizixuan.firstdream.exception.ErrorCode;
import jsu.weizixuan.firstdream.module.cache.hotkey.HotKeyDetector;
import jsu.weizixuan.firstdream.module.counter.service.CounterService;
import jsu.weizixuan.firstdream.module.knowpost.mapper.KnowPostMapper;
import jsu.weizixuan.firstdream.module.knowpost.pojo.entity.KnowPost;
import jsu.weizixuan.firstdream.module.knowpost.pojo.entity.KnowPostDetailRow;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.KnowPostDetailResponse;
import jsu.weizixuan.firstdream.module.knowpost.service.FeedCacheService;
import jsu.weizixuan.firstdream.module.knowpost.service.KnowPostService;
import jsu.weizixuan.firstdream.module.storage.config.OssProperties;
import jsu.weizixuan.firstdream.utils.SnowflakeIdGenerator;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
@RequiredArgsConstructor
public class KnowPostServiceImpl implements KnowPostService {

    private final KnowPostMapper mapper;
    @Resource
    private final SnowflakeIdGenerator idGen;
    private final ObjectMapper objectMapper;
    private final OssProperties ossProperties;
    private final FeedCacheService feedCacheService;
    private final CounterService counterService;
    private final UserCounterService userCounterService;
    private final StringRedisTemplate redis;
    private final HotKeyDetector hotKey;
    private static final Logger log = LoggerFactory.getLogger(KnowPostServiceImpl.class);
    private static final int DETAIL_LAYOUT_VER = 1;
    private final ConcurrentHashMap<String, Object> singleFlight = new ConcurrentHashMap<>();
    private final RagIndexService ragIndexService;

    /**
     * 创建草稿并返回新 ID。
     */
    @Transactional
    public long createDraft(long creatorId) {
        long id = idGen.nextId();
        Instant now = Instant.now();
        KnowPost post = KnowPost.builder()
                .id(id)
                .creatorId(creatorId)
                .status("draft")
                .type("image_text")
                .visible("public")
                .isTop(false)
                .createTime(now)
                .updateTime(now)
                .build();
        mapper.insertDraft(post);
        return id;
    }

    /**
     * 确认内容上传（写入 objectKey、etag、大小、校验和，并生成公共 URL）。
     */
    @Transactional
    public void confirmContent(long creatorId, long id, String objectKey, String etag, Long size, String sha256) {
        // 缓存双删（更新前先删除）
        feedCacheService.deleteAllFeedCaches();
        feedCacheService.deleteMyFeedCaches(creatorId);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
        KnowPost post = KnowPost.builder()
                .id(id)
                .creatorId(creatorId)
                .contentObjectKey(objectKey)
                .contentEtag(etag)
                .contentSize(size)
                .contentSha256(sha256)
                .contentUrl(publicUrl(objectKey))
                .updateTime(Instant.now())
                .build();
        int updated = mapper.updateContent(post);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }
        // 更新后再次删除，避免并发下写回旧值
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);

//        // 触发一次预索引（草稿阶段可能因可见性/状态被跳过）
//        try {
//            ragIndexService.ensureIndexed(id);
//        } catch (Exception e) {
//            log.warn("Pre-index after content confirm failed, post {}: {}", id, e.getMessage());
//        }
    }

    /**
     * 更新元数据：标题、标签、可见性、置顶、图片列表等。
     */
    @Transactional
    public void updateMetadata(long creatorId, long id, String title, Long tagId, List<String> tags, List<String> imgUrls, String visible, Boolean isTop, String description) {
        // 缓存双删（更新前先删除）
        feedCacheService.deleteAllFeedCaches();
        feedCacheService.deleteMyFeedCaches(creatorId);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
        KnowPost post = KnowPost.builder()
                .id(id)
                .creatorId(creatorId)
                .title(title)
                .tagId(tagId)
                .tags(toJsonOrNull(tags))
                .imgUrls(toJsonOrNull(imgUrls))
                .visible(visible)
                .isTop(isTop)
                .description(description)
                .type("image_text")
                .updateTime(Instant.now())
                .build();

        int updated = mapper.updateMetadata(post);

        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }
        // 更新后再次删除，避免并发下写回旧值
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    /**
     * 发布草稿，设置状态与发布时间。
     */
    @Transactional
    public void publish(long creatorId, long id) {
        // 缓存双删（更新前先删除）
        feedCacheService.deleteAllFeedCaches();
        feedCacheService.deleteMyFeedCaches(creatorId);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
        int updated = mapper.publish(id, creatorId);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }
        try {
            userCounterService.incrementPosts(creatorId, 1);
        } catch (Exception ignored) {
        }

        // 更新后再次删除，避免并发下写回旧值
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);

        // 发布成功后触发一次预索引，减少首次问答冷启动
        try {
            ragIndexService.ensureIndexed(id);
        } catch (Exception e) {
            log.warn("Pre-index after publish failed, post {}: {}", id, e.getMessage());
        }
    }

    /**
     * 设置置顶。
     */
    @Transactional
    public void updateTop(long creatorId, long id, boolean isTop) {
        feedCacheService.deleteAllFeedCaches();
        feedCacheService.deleteMyFeedCaches(creatorId);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
        int updated = mapper.updateTop(id, creatorId, isTop);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    /**
     * 设置可见性（权限）。
     */
    @Transactional
    public void updateVisibility(long creatorId, long id, String visible) {
        if (!isValidVisible(visible)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "可见性取值非法");
        }
        feedCacheService.deleteAllFeedCaches();
        feedCacheService.deleteMyFeedCaches(creatorId);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
        int updated = mapper.updateVisibility(id, creatorId, visible);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    /**
     * 软删除。
     */
    @Transactional
    public void delete(long creatorId, long id) {
        feedCacheService.deleteAllFeedCaches();
        feedCacheService.deleteMyFeedCaches(creatorId);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
        int updated = mapper.softDelete(id, creatorId);
        if (updated == 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "草稿不存在或无权限");
        }
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    private boolean isValidVisible(String visible) {
        if (visible == null) return false;
        return switch (visible) {
            case "public", "followers", "school", "private", "unlisted" -> true;
            default -> false;
        };
    }

    private String toJsonOrNull(List<String> list) {
        if (list == null) return null;
        try {
            return objectMapper.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "JSON 处理失败");
        }
    }

    private String publicUrl(String objectKey) {
        String publicDomain = ossProperties.getPublicDomain();
        if (publicDomain != null && !publicDomain.isBlank()) {
            return publicDomain.replaceAll("/$", "") + "/" + objectKey;
        }
        return "https://" + ossProperties.getBucket() + "." + ossProperties.getEndpoint() + "/" + objectKey;
    }

    /**
     * 获取知文详情（含作者信息、图片列表）。
     * - 公开策略：published + public 可匿名访问；否则需作者本人访问。
     * - 软删除内容不可见。
     */
    @Transactional(readOnly = true)
    public KnowPostDetailResponse getDetail(long id, Long currentUserIdNullable) {
        String pageKey = "knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER;

        // 阶段1：尝试从Redis缓存获取数据
        String cached = redis.opsForValue().get(pageKey);
        if (cached != null) {
            if ("NULL".equals(cached)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "内容不存在");
            }
            try {
                KnowPostDetailResponse base = objectMapper.readValue(cached, KnowPostDetailResponse.class);
                hotKey.record(pageKey); // 记录热点键
                maybeExtendTtlDetail(pageKey); // 可能延长TTL

                // 合并计数器缓存中的统计数据
                String cntKey = "feed:count:" + id;
                String cntJson = redis.opsForValue().get(cntKey);
                Long likeCount = base.likeCount();
                Long favoriteCount = base.favoriteCount();
                if (cntJson != null) {
                    try {
                        Map<String, Long> cm = objectMapper.readValue(cntJson, new TypeReference<Map<String, Long>>() {
                        });
                        likeCount = cm.getOrDefault("like", likeCount == null ? 0L : likeCount);
                        favoriteCount = cm.getOrDefault("fav", favoriteCount == null ? 0L : favoriteCount);
                    } catch (Exception ignored) {
                    }
                }

                // 检查当前用户是否已点赞/收藏
                boolean liked = currentUserIdNullable != null && counterService.isLiked("knowpost", String.valueOf(id), currentUserIdNullable);
                boolean faved = currentUserIdNullable != null && counterService.isFaved("knowpost", String.valueOf(id), currentUserIdNullable);
                log.info("detail source=page key={}", pageKey);

                // 返回缓存数据并更新用户交互状态
                return new KnowPostDetailResponse(
                        String.valueOf(id),
                        base.title(),
                        base.description(),
                        base.contentUrl(),
                        base.images(),
                        base.tags(),
                        base.authorId(),
                        base.authorAvatar(),
                        base.authorNickname(),
                        base.authorTagJson(),
                        likeCount,
                        favoriteCount,
                        liked,
                        faved,
                        base.isTop(),
                        base.visible(),
                        base.type(),
                        base.publishTime()
                );
            } catch (Exception ignored) {
            }
        }

        // 阶段2：使用单飞模式防止缓存穿透
        Object lock = singleFlight.computeIfAbsent(pageKey, k -> new Object());
        synchronized (lock) {
            // 再次检查缓存，防止在获取锁的过程中已有其他线程写入
            String again = redis.opsForValue().get(pageKey);
            if (again != null && !"NULL".equals(again)) {
                try {
                    KnowPostDetailResponse base = objectMapper.readValue(again, KnowPostDetailResponse.class);
                    hotKey.record(pageKey);
                    maybeExtendTtlDetail(pageKey);

                    // 合并计数器缓存中的统计数据
                    String cntKey = "feed:count:" + id;
                    String cntJson = redis.opsForValue().get(cntKey);
                    Long likeCount = base.likeCount();
                    Long favoriteCount = base.favoriteCount();
                    if (cntJson != null) {
                        try {
                            Map<String, Long> cm = objectMapper.readValue(cntJson, new TypeReference<Map<String, Long>>() {
                            });
                            likeCount = cm.getOrDefault("like", likeCount == null ? 0L : likeCount);
                            favoriteCount = cm.getOrDefault("fav", favoriteCount == null ? 0L : favoriteCount);
                        } catch (Exception ignored) {
                        }
                    }

                    boolean liked = currentUserIdNullable != null && counterService.isLiked("knowpost", String.valueOf(id), currentUserIdNullable);
                    boolean faved = currentUserIdNullable != null && counterService.isFaved("knowpost", String.valueOf(id), currentUserIdNullable);
                    log.info("detail source=page(after-flight) key={}", pageKey);
                    singleFlight.remove(pageKey);

                    // 返回缓存数据（在单飞模式中第二次获取到缓存）
                    return new KnowPostDetailResponse(
                            String.valueOf(id),
                            base.title(),
                            base.description(),
                            base.contentUrl(),
                            base.images(),
                            base.tags(),
                            base.authorId(),
                            base.authorAvatar(),
                            base.authorNickname(),
                            base.authorTagJson(),
                            likeCount,
                            favoriteCount,
                            liked,
                            faved,
                            base.isTop(),
                            base.visible(),
                            base.type(),
                            base.publishTime()
                    );
                } catch (Exception ignored) {
                }
            }

            // 阶段3：从数据库查询数据
            KnowPostDetailRow row = mapper.findDetailById(id);
            if (row == null || "deleted".equals(row.getStatus())) {
                // 设置空值缓存，防止频繁查询不存在的ID
                redis.opsForValue().set(pageKey, "NULL", java.time.Duration.ofSeconds(30 + java.util.concurrent.ThreadLocalRandom.current().nextInt(31)));
                singleFlight.remove(pageKey);
                throw new BusinessException(ErrorCode.BAD_REQUEST, "内容不存在");
            }

            // 权限验证：仅公开内容可匿名访问，否则需为作者
            boolean isPublic = "published".equals(row.getStatus()) && "public".equals(row.getVisible());
            boolean isOwner = currentUserIdNullable != null && row.getCreatorId() != null && currentUserIdNullable.equals(row.getCreatorId());
            if (!isPublic && !isOwner) {
                singleFlight.remove(pageKey);
                throw new BusinessException(ErrorCode.BAD_REQUEST, "无权限查看");
            }

            // 解析JSON数据并获取计数
            List<String> images = parseStringArray(row.getImgUrls());
            List<String> tags = parseStringArray(row.getTags());
            Map<String, Long> counts = counterService.getCounts("knowpost", String.valueOf(row.getId()), List.of("like", "fav"));
            Long likeCount = counts.getOrDefault("like", 0L);
            Long favoriteCount = counts.getOrDefault("fav", 0L);

            // 构建响应对象
            KnowPostDetailResponse resp = new KnowPostDetailResponse(
                    String.valueOf(row.getId()),
                    row.getTitle(),
                    row.getDescription(),
                    row.getContentUrl(),
                    images,
                    tags,
                    String.valueOf(row.getCreatorId()),
                    row.getAuthorAvatar(),
                    row.getAuthorNickname(),
                    row.getAuthorTagJson(),
                    likeCount,
                    favoriteCount,
                    null, // 临时设置为null，稍后更新
                    null, // 临时设置为null，稍后更新
                    row.getIsTop(),
                    row.getVisible(),
                    row.getType(),
                    row.getPublishTime()
            );

            // 将数据写入Redis缓存
            try {
                String json = objectMapper.writeValueAsString(resp);
                int baseTtl = 60;
                int jitter = java.util.concurrent.ThreadLocalRandom.current().nextInt(30);
                int target = hotKey.ttlForPublic(baseTtl, pageKey);
                redis.opsForValue().set(pageKey, json, java.time.Duration.ofSeconds(Math.max(target, baseTtl + jitter)));
                log.info("detail source=db key={}", pageKey);
            } catch (Exception ignored) {
            }

            // 检查当前用户是否已点赞/收藏
            boolean liked = currentUserIdNullable != null && counterService.isLiked("knowpost", String.valueOf(row.getId()), currentUserIdNullable);
            boolean faved = currentUserIdNullable != null && counterService.isFaved("knowpost", String.valueOf(row.getId()), currentUserIdNullable);
            singleFlight.remove(pageKey);

            // 返回数据库查询结果并更新用户交互状态
            return new KnowPostDetailResponse(
                    String.valueOf(row.getId()),
                    resp.title(),
                    resp.description(),
                    resp.contentUrl(),
                    resp.images(),
                    resp.tags(),
                    resp.authorId(),
                    resp.authorAvatar(),
                    resp.authorNickname(),
                    resp.authorTagJson(),
                    resp.likeCount(),
                    resp.favoriteCount(),
                    liked,
                    faved,
                    resp.isTop(),
                    resp.visible(),
                    resp.type(),
                    resp.publishTime()
            );
        }
    }


    /**
     * 可能延长缓存的TTL
     *
     * @param key
     */
    private void maybeExtendTtlDetail(String key) {
        int baseTtl = 60;
        int target = hotKey.ttlForPublic(baseTtl, key);
        Long currentTtl = redis.getExpire(key);
        if (currentTtl < target) {
            redis.expire(key, java.time.Duration.ofSeconds(target));
        }
    }

    private List<String> parseStringArray(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}
