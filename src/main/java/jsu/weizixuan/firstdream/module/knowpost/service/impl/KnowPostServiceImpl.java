package jsu.weizixuan.firstdream.module.knowpost.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.Resource;
import jsu.weizixuan.firstdream.exception.BusinessException;
import jsu.weizixuan.firstdream.exception.ErrorCode;
import jsu.weizixuan.firstdream.module.cache.hotkey.HotKeyDetector;
import jsu.weizixuan.firstdream.module.counter.service.CounterService;
import jsu.weizixuan.firstdream.module.counter.service.UserCounterService;
import jsu.weizixuan.firstdream.module.knowpost.mapper.KnowPostMapper;
import jsu.weizixuan.firstdream.module.knowpost.pojo.entity.KnowPost;
import jsu.weizixuan.firstdream.module.knowpost.pojo.entity.KnowPostDetailRow;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.KnowPostDetailResponse;
import jsu.weizixuan.firstdream.module.knowpost.service.FeedCacheService;
import jsu.weizixuan.firstdream.module.knowpost.service.KnowPostService;
import jsu.weizixuan.firstdream.module.relation.mapper.OutboxMapper;
import jsu.weizixuan.firstdream.module.storage.config.OssProperties;
import jsu.weizixuan.firstdream.utils.SnowflakeIdGenerator;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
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
    private final OutboxMapper outboxMapper;
    private final RabbitTemplate rabbitTemplate;
    private static final Logger log = LoggerFactory.getLogger(KnowPostServiceImpl.class);
    private static final int DETAIL_LAYOUT_VER = 1;
    private final ConcurrentHashMap<String, Object> singleFlight = new ConcurrentHashMap<>();
//    private final RagIndexService ragIndexService;

    /**
     * 创建知识帖文草稿
     * <p>使用雪花算法生成分布式ID，创建初始状态为草稿的知识帖文记录。</p>
     * <p>默认设置：</p>
     * <ul>
     *   <li>状态：draft</li>
     *   <li>类型：image_text</li>
     *   <li>可见性：public</li>
     *   <li>置顶：false</li>
     * </ul>
     *
     * @param creatorId 创建者用户ID
     * @return 新创建的知识帖文ID（雪花算法生成的长整型）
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
     * 确认内容上传并更新对象存储信息
     * <p>在客户端完成文件上传到OSS后，调用此接口确认并写入对象存储元信息。</p>
     * <p>执行流程：</p>
     * <ol>
     *   <li>缓存双删（更新前后各删一次，延迟200ms）</li>
     *   <li>更新数据库记录（objectKey/etag/size/sha256/contentUrl）</li>
     *   <li>生成公共访问URL</li>
     * </ol>
     *
     * @param creatorId 创建者用户ID，用于权限验证
     * @param id 知识帖文ID
     * @param objectKey OSS对象存储键
     * @param etag OSS ETag值，用于验证文件完整性
     * @param size 文件大小（字节）
     * @param sha256 文件SHA256校验和
     * @throws BusinessException 当草稿不存在或无权限修改时抛出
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
     * 更新知识帖文元数据
     * <p>支持更新知识帖文的各类元信息，包括标题、标签、封面图、可见性等。</p>
     * <p>注意事项：</p>
     * <ul>
     *   <li>tags和imgUrls会被序列化为JSON存储</li>
     *   <li>执行缓存双删策略保证一致性</li>
     *   <li>需要草稿归属权验证</li>
     * </ul>
     *
     * @param creatorId 创建者用户ID，用于权限验证
     * @param id 知识帖文ID
     * @param title 标题（可选）
     * @param tagId 分类标签ID（可选）
     * @param tags 标签数组，会被序列化为JSON（可选）
     * @param imgUrls 图片URL数组，会被序列化为JSON（可选）
     * @param visible 可见性：public/followers/school/private/unlisted
     * @param isTop 是否置顶（可选）
     * @param description 摘要描述（可选）
     * @throws BusinessException 当草稿不存在或无权限修改时抛出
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

        // ✅ 新增：如果已经发布，需要更新ES索引
        try {
            KnowPostDetailRow current = mapper.findDetailById(id);
            if (current != null && "published".equals(current.getStatus())) {
                sendSearchIndexMessage(id, "upsert");
            }
        } catch (Exception e) {
            log.error("检查发布状态失败: {}", e.getMessage());
        }

        // 更新后再次删除，避免并发下写回旧值
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    /**
     * 发布知识帖文
     * <p>将草稿状态变更为已发布，并执行以下操作：</p>
     * <ol>
     *   <li>更新状态为published，设置发布时间</li>
     *   <li>增加用户的发布计数（异步，失败不影响主流程）</li>
     *   <li>触发RAG预索引（异步，失败不影响主流程）</li>
     *   <li>执行缓存双删</li>
     * </ol>
     *
     * @param creatorId 创建者用户ID，用于权限验证
     * @param id 知识帖文ID
     * @throws BusinessException 当草稿不存在或无权限发布时抛出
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

        // ✅ 新增：发送MQ消息触发ES索引更新
        sendSearchIndexMessage(id, "upsert");

        // 更新后再次删除，避免并发下写回旧值
        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);

        // 发布成功后触发一次预索引，减少首次问答冷启动
//        try {
//            ragIndexService.ensureIndexed(id);
//        } catch (Exception e) {
//            log.warn("Pre-index after publish failed, post {}: {}", id, e.getMessage());
//        }
    }

    /**
     * 更新知识帖文置顶状态
     * <p>置顶的内容会在个人发布列表中优先展示。</p>
     * <p>执行缓存双删确保Feed流一致性。</p>
     *
     * @param creatorId 创建者用户ID，用于权限验证
     * @param id 知识帖文ID
     * @param isTop 是否置顶
     * @throws BusinessException 当内容不存在或无权限修改时抛出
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

        // ✅ 新增：如果已经发布，需要更新ES索引
        sendSearchIndexMessageIfPublished(id);

        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    /**
     * 更新知识帖文可见性
     * <p>支持的可见性级别：</p>
     * <ul>
     *   <li><b>public</b>: 完全公开，所有人可见</li>
     *   <li><b>followers</b>: 仅粉丝可见</li>
     *   <li><b>school</b>: 同校用户可见</li>
     *   <li><b>private</b>: 仅自己可见</li>
     *   <li><b>unlisted</b>: 不列出（有链接可访问）</li>
     * </ul>
     *
     * @param creatorId 创建者用户ID，用于权限验证
     * @param id 知识帖文ID
     * @param visible 可见性级别
     * @throws BusinessException 当内容不存在、无权限修改或可见性值非法时抛出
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

        // ✅ 新增：如果已经发布，需要更新ES索引
        sendSearchIndexMessageIfPublished(id);

        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    /**
     * 软删除知识帖文
     * <p>并非真正删除数据，而是将状态更新为deleted。</p>
     * <p>软删除的优势：</p>
     * <ul>
     *   <li>数据可恢复</li>
     *   <li>保留审计记录</li>
     *   <li>所有查询自动过滤deleted状态</li>
     * </ul>
     *
     * @param creatorId 创建者用户ID，用于权限验证
     * @param id 知识帖文ID
     * @throws BusinessException 当内容不存在或无权限删除时抛出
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

        // ✅ 新增：发送MQ消息触发ES索引删除
        sendSearchIndexMessage(id, "delete");

        feedCacheService.doubleDeleteAll(200);
        feedCacheService.doubleDeleteMy(creatorId, 200);
        redis.delete("knowpost:detail:" + id + ":v" + DETAIL_LAYOUT_VER);
    }

    /**
     * 验证可见性参数是否合法
     *
     * @param visible 可见性参数
     * @return true-合法，false-非法
     */
    private boolean isValidVisible(String visible) {
        if (visible == null) return false;
        return switch (visible) {
            case "public", "followers", "school", "private", "unlisted" -> true;
            default -> false;
        };
    }

    /**
     * 将字符串列表序列化为JSON
     * <p>用于存储tags和imgUrls等数组类型字段。</p>
     *
     * @param list 字符串列表，可为null
     * @return JSON字符串，输入为null时返回null
     * @throws BusinessException 当JSON序列化失败时抛出
     */
    private String toJsonOrNull(List<String> list) {
        if (list == null) return null;
        try {
            return objectMapper.writeValueAsString(list);
        } catch (JsonProcessingException e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "JSON 处理失败");
        }
    }

    /**
     * 生成对象存储的公共访问URL
     * <p>优先使用配置的自定义域名，否则使用OSS默认域名。</p>
     *
     * @param objectKey OSS对象键
     * @return 完整的HTTP访问URL
     */
    private String publicUrl(String objectKey) {
        String publicDomain = ossProperties.getPublicDomain();
        if (publicDomain != null && !publicDomain.isBlank()) {
            return publicDomain.replaceAll("/$", "") + "/" + objectKey;
        }
        return "https://" + ossProperties.getBucket() + "." + ossProperties.getEndpoint() + "/" + objectKey;
    }

    /**
     * 获取知识帖文详情
     * <p>采用多级缓存策略和单飞模式优化查询性能：</p>
     * <ol>
     *   <li>L1: Redis页面缓存（详情数据）</li>
     *   <li>L2: 单飞模式防止并发穿透</li>
     *   <li>L3: 数据库查询</li>
     * </ol>
     * <p>访问控制：</p>
     * <ul>
     *   <li>公开内容（status=published AND visible=public）：匿名可访问</li>
     *   <li>其他内容：仅作者可访问</li>
     *   <li>软删除内容：不可见</li>
     * </ul>
     * <p>缓存策略：</p>
     * <ul>
     *   <li>基础TTL: 60秒 + 随机0-30秒抖动</li>
     *   <li>热点内容自动延长TTL</li>
     *   <li>用户维度状态（liked/faved）实时计算，不缓存</li>
     * </ul>
     *
     * @param id 知识帖文ID
     * @param currentUserIdNullable 当前用户ID，可为null（表示匿名访问）
     * @return 知识帖文详情，包含作者信息、图片列表、计数等
     * @throws BusinessException 当内容不存在、已删除或无权限访问时抛出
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
     * 根据热点级别动态延长详情缓存TTL
     * <p>通过热点检测器判断缓存访问频率，自动延长热点内容的缓存时间。</p>
     * <p>策略：</p>
     * <ul>
     *   <li>冷门内容：保持基础TTL（60秒）</li>
     *   <li>温热内容：延长至5分钟</li>
     *   <li>热门内容：延长至30分钟</li>
     * </ul>
     *
     * @param key Redis缓存键
     */
    private void maybeExtendTtlDetail(String key) {
        int baseTtl = 60;
        int target = hotKey.ttlForPublic(baseTtl, key);
        Long currentTtl = redis.getExpire(key);
        if (currentTtl < target) {
            redis.expire(key, java.time.Duration.ofSeconds(target));
        }
    }

    /**
     * 解析JSON数组字符串为字符串列表
     * <p>用于解析数据库存储的tags和imgUrls等JSON字段。</p>
     * <p>容错处理：解析失败时返回空列表而非抛异常。</p>
     *
     * @param json JSON数组字符串，可为null或空
     * @return 字符串列表，输入为null、空字符串或解析失败时返回空列表
     */
    private List<String> parseStringArray(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * 发送搜索索引更新消息到RabbitMQ
     * <p>用于在知识帖文变更时触发Elasticsearch索引的增量更新。</p>
     *
     * @param id 知识帖文ID
     * @param op 操作类型：upsert（更新/插入）或delete（软删除）
     */
    private void sendSearchIndexMessage(Long id, String op) {
        try {
            Long outId = idGen.nextId();
            Map<String, Object> payload = Map.of(
                "entity", "knowpost",
                "op", op,
                "id", id
            );
            String payloadJson = objectMapper.writeValueAsString(payload);

            // 写outbox表（保持数据一致性）
            try {
                outboxMapper.insert(outId, "knowpost", id, op, payloadJson);
            } catch (Exception e) {
                log.warn("写入outbox表失败: {}", e.getMessage());
            }

            // 直接发送到RabbitMQ（当前项目方式，不使用Canal）
            rabbitTemplate.convertAndSend(
                "outbox.exchange",
                "search.outbox.routingKey",
                payloadJson
            );

            log.info("发送ES索引{}消息成功: id={}", op, id);
        } catch (Exception e) {
            log.error("发送ES索引{}消息失败: id={}, error={}", op, id, e.getMessage());
            // 不抛出异常，避免影响主业务
        }
    }

    /**
     * 检查知识帖文是否已发布，如果是则发送ES索引更新消息
     * <p>用于在元数据更新时智能判断是否需要更新搜索索引。</p>
     *
     * @param id 知识帖文ID
     */
    private void sendSearchIndexMessageIfPublished(Long id) {
        try {
            KnowPostDetailRow current = mapper.findDetailById(id);
            if (current != null && "published".equals(current.getStatus())) {
                sendSearchIndexMessage(id, "upsert");
            }
        } catch (Exception e) {
            log.error("检查发布状态失败: id={}, error={}", id, e.getMessage());
        }
    }
}
