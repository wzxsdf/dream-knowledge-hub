package jsu.weizixuan.firstdream.module.knowpost.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;

import jsu.weizixuan.firstdream.module.cache.hotkey.HotKeyDetector;
import jsu.weizixuan.firstdream.module.counter.service.CounterService;
import jsu.weizixuan.firstdream.module.knowpost.mapper.KnowPostMapper;
import jsu.weizixuan.firstdream.module.knowpost.pojo.entity.KnowPostDetailRow;
import jsu.weizixuan.firstdream.module.knowpost.pojo.entity.KnowPostFeedRow;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.FeedItemResponse;
import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.FeedPageResponse;
import jsu.weizixuan.firstdream.module.knowpost.service.KnowPostFeedService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class KnowPostFeedServiceImpl implements KnowPostFeedService {

    private final KnowPostMapper mapper;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final CounterService counterService;
    private final Cache<String, FeedPageResponse> feedPublicCache;
    private final Cache<String, FeedPageResponse> feedMineCache;
    private final HotKeyDetector hotKey;
    private static final Logger log = LoggerFactory.getLogger(KnowPostFeedServiceImpl.class);
    private static final int LAYOUT_VER = 1;
    private final ConcurrentHashMap<String, Object> singleFlight = new ConcurrentHashMap<>();

    /**
     * 构造函数：注入 Mapper、Redis、对象映射器、计数服务与本地缓存。
     * @param mapper 数据访问层
     * @param redis Redis 客户端
     * @param objectMapper JSON 序列化/反序列化器
     * @param counterService 点赞/收藏计数服务
     * @param feedPublicCache 首页公共 Feed 本地缓存
     * @param feedMineCache 我的发布 Feed 本地缓存
     * @param hotKey 热点 Key 检测器，用于动态延长 TTL
     */
    @Autowired
    public KnowPostFeedServiceImpl(
            KnowPostMapper mapper,
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            CounterService counterService,
            @Qualifier("feedPublicCache") Cache<String, FeedPageResponse> feedPublicCache,
            @Qualifier("feedMineCache") Cache<String, FeedPageResponse> feedMineCache,
            HotKeyDetector hotKey
    ) {
        this.mapper = mapper;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.counterService = counterService;
        this.feedPublicCache = feedPublicCache;
        this.feedMineCache = feedMineCache;
        this.hotKey = hotKey;
    }

    /**
     * 生成公共 Feed 页面的缓存 Key（包含分页与布局版本）。
     * @param page 页码（1 起）
     * @param size 每页大小
     * @return Redis/Page 缓存的 Key
     */
    private String cacheKey(int page, int size) {
        return "feed:public:" + size + ":" + page + ":v" + LAYOUT_VER;
    }

    /**
     * 获取公开的首页 Feed（按发布时间倒序，不受置顶影响）。
     * 采用三级缓存：本地 Caffeine、Redis 页面缓存、Redis 片段缓存（ids/item/count）。
     *
     * @param page                  页码（≥1）
     * @param size                  每页数量（1~50）
     * @param currentUserIdNullable 当前用户 ID（为空表示匿名）
     * @return 带分页信息的 Feed 列表（liked/faved 为用户维度）
     */
    @Override
    public FeedPageResponse getPublicFeed(int page, int size, Long currentUserIdNullable) {
        // 阶段1：参数校验与缓存键生成
        int safeSize = Math.min(Math.max(size, 1), 50);  // 限制每页大小在1-50之间
        int safePage = Math.max(page, 1);  // 页码至少为1
        String key = cacheKey(safePage, safeSize);  // 本地缓存键
        // 按小时分片的片段缓存键：降低跨小时内容更新导致的大面积失效风险
        // 将分页维度（size/page）与时间维度（hourSlot）组合，避免热门页在整站失效时同时回源
        long hourSlot = System.currentTimeMillis() / 3600000L;  // 计算当前小时
        String idsKey = "feed:public:ids:" + safeSize + ":" + hourSlot + ":" + safePage;  // ID列表缓存键
        String hasMoreKey = "feed:public:ids:" + safeSize + ":" + hourSlot + ":" + safePage + ":hasMore";  // 分页信息缓存键

        // 阶段2：本地缓存检查
        FeedPageResponse local = feedPublicCache.getIfPresent(key);
        if (local != null) {
            hotKey.record(key);  // 记录热点键
            maybeExtendTtlPublic(key);  // 可能延长TTL
            log.info("feed.public source=local key={} page={} size={}", key, safePage, safeSize);
            List<FeedItemResponse> enrichedLocal = enrich(local.items(), currentUserIdNullable);  // 添加用户维度状态
            return new FeedPageResponse(enrichedLocal, local.page(), local.size(), local.hasMore());
        }

        // 阶段3：Redis页面缓存检查（L2缓存，完整页面数据，一次网络调用）
        String cached = redis.opsForValue().get(key);
        if (cached != null) {
            try {
                FeedPageResponse cachedResp = objectMapper.readValue(cached, FeedPageResponse.class);
                boolean hasCounts = cachedResp.items() != null && cachedResp.items().stream()
                        .allMatch(it -> it.likeCount() != null && it.favoriteCount() != null);
                if (hasCounts) {
                    // 覆盖用户维度状态，不写回缓存（避免混淆不同用户）
                    feedPublicCache.put(key, cachedResp);
                    hotKey.record(key);
                    maybeExtendTtlPublic(key);
                    log.info("feed.public source=page key={} page={} size={}", key, safePage, safeSize);
                    // 异步修复片段缓存，保证片段缓存的可用性
                    CompletableFuture.runAsync(() -> repairFragmentsFromPage(cachedResp, idsKey, hasMoreKey, safePage, safeSize));
                    List<FeedItemResponse> enriched = enrich(cachedResp.items(), currentUserIdNullable);
                    return new FeedPageResponse(enriched, cachedResp.page(), cachedResp.size(), cachedResp.hasMore());
                }
                // 若缓存缺少计数字段，回源构建并覆盖缓存
            } catch (Exception ignored) {
                // 反序列化失败则走数据库并覆盖缓存
            }
        }

        // 阶段4：Redis片段缓存组装（L3缓存，需要多次网络调用，作为页面缓存未命中时的降级方案）
        FeedPageResponse fromCache = assembleFromCache(idsKey, hasMoreKey, safePage, safeSize, currentUserIdNullable);
        if (fromCache != null) {
            feedPublicCache.put(key, fromCache);  // 更新本地缓存
            hotKey.record(key);
            maybeExtendTtlPublic(key);
            log.info("feed.public source=fragment key={} page={} size={}", key, safePage, safeSize);
            return fromCache;
        }

        // 阶段5：单航班机制（防止缓存击穿）
        // 单航班机制：以 idsKey 作为"航班号"
        // 并发下同一页只允许一个请求回源数据库，其余在锁内优先重查缓存，避免击穿惊群
        Object lock = singleFlight.computeIfAbsent(idsKey, k -> new Object());
        synchronized (lock) {
            // 重查本地缓存，避免其他线程已填充
            FeedPageResponse localAgain = feedPublicCache.getIfPresent(key);
            if (localAgain != null) {
                singleFlight.remove(idsKey);
                List<FeedItemResponse> enriched = enrich(localAgain.items(), currentUserIdNullable);
                return new FeedPageResponse(enriched, localAgain.page(), localAgain.size(), localAgain.hasMore());
            }

            // 重查Redis页面缓存
            String pageAgain = redis.opsForValue().get(key);
            if (pageAgain != null) {
                try {
                    FeedPageResponse pageResp = objectMapper.readValue(pageAgain, FeedPageResponse.class);
                    boolean hasCounts = pageResp.items() != null && pageResp.items().stream()
                            .allMatch(it -> it.likeCount() != null && it.favoriteCount() != null);
                    if (hasCounts) {
                        feedPublicCache.put(key, pageResp);
                        hotKey.record(key);
                        maybeExtendTtlPublic(key);
                        singleFlight.remove(idsKey);
                        log.info("feed.public source=page(after-flight) key={} page={} size={}", key, safePage, safeSize);
                        CompletableFuture.runAsync(() -> repairFragmentsFromPage(pageResp, idsKey, hasMoreKey, safePage, safeSize));
                        List<FeedItemResponse> enriched = enrich(pageResp.items(), currentUserIdNullable);
                        return new FeedPageResponse(enriched, pageResp.page(), pageResp.size(), pageResp.hasMore());
                    }
                } catch (Exception ignored) {}
            }

            // 重查Redis片段缓存
            FeedPageResponse fragmentAgain = assembleFromCache(idsKey, hasMoreKey, safePage, safeSize, currentUserIdNullable);
            if (fragmentAgain != null) {
                feedPublicCache.put(key, fragmentAgain);
                hotKey.record(key);
                maybeExtendTtlPublic(key);
                log.info("feed.public source=fragment(after-flight) key={} page={} size={}", key, safePage, safeSize);
                singleFlight.remove(idsKey);
                return fragmentAgain;
            }

            // 阶段6：数据库回源查询
            // 数据库回源：读取 size+1 以判断是否有下一页，后裁剪为当前页
            int offset = (safePage - 1) * safeSize;
            List<KnowPostFeedRow> rows = mapper.listFeedPublic(safeSize + 1, offset);
            boolean hasMore = rows.size() > safeSize;
            if (hasMore) {
                rows = rows.subList(0, safeSize);  // 裁剪多余数据
            }

            // 构建基础列表（计数已填充），liked/faved 置为 null 以免污染用户维度缓存
            List<FeedItemResponse> items = mapRowsToItems(rows, null, false);

            FeedPageResponse respForCache = new FeedPageResponse(items, safePage, safeSize, hasMore);
            // 片段缓存（ids/item/count）TTL 更长并加入随机抖动，降低同一时刻大量过期
            int baseTtl = 60;
            int jitter = ThreadLocalRandom.current().nextInt(30);
            Duration frTtl = Duration.ofSeconds(baseTtl + jitter);

            // 页面缓存 TTL 更短（10~20s），用于快速返回但不承载用户态
            Duration pageTtl = Duration.ofSeconds(10 + ThreadLocalRandom.current().nextInt(11));
            writeCaches(key, idsKey, hasMoreKey, safePage, safeSize, rows, items, hasMore, frTtl, pageTtl);  // 写入各级缓存
            feedPublicCache.put(key, respForCache);
            hotKey.record(key);
            // 返回时覆盖用户维度状态，不写回缓存
            List<FeedItemResponse> enriched = enrich(items, currentUserIdNullable);
            log.info("feed.public source=db key={} page={} size={} hasMore={}", key, safePage, safeSize, hasMore);
            // 释放单航班锁，允许后续请求正常进入
            singleFlight.remove(idsKey);
            return new FeedPageResponse(enriched, safePage, safeSize, hasMore);
        }
    }


    /**
     * 叠加用户维度状态，将 liked/faved 根据用户计算覆盖到列表上。
     * 不改写底层缓存，避免不同用户状态互相污染。
     * @param base 基础列表（含计数）
     * @param uid 用户 ID（可空）
     * @return 叠加 liked/faved 的列表
     */
    private List<FeedItemResponse> enrich(List<FeedItemResponse> base, Long uid) {
        List<FeedItemResponse> out = new ArrayList<>(base.size());
        for (FeedItemResponse it : base) {
            boolean liked = uid != null && counterService.isLiked("knowpost", it.id(), uid);
            boolean faved = uid != null && counterService.isFaved("knowpost", it.id(), uid);
            out.add(new FeedItemResponse(
                    it.id(), it.title(), it.description(), it.coverImage(), it.tags(), it.authorAvatar(), it.authorNickname(), it.tagJson(), it.likeCount(), it.favoriteCount(), liked, faved, it.isTop()
            ));
        }
        return out;
    }

    /**
     * 从 Redis 片段缓存组装页面：
     * - idsKey：列表 ID 顺序
     * - itemKey：每个条目基础信息
     * - countKey：点赞/收藏计数
     * 若缺片段则回源修补并写回软缓存。
     * @param idsKey Redis 列表 Key
     * @param hasMoreKey Redis 软缓存 hasMore Key
     * @param page 页码
     * @param size 每页大小
     * @param uid 当前用户 ID（用于 liked/faved）
     * @return 组装完成的页面；不存在时返回 null
     */
    private FeedPageResponse assembleFromCache(String idsKey, String hasMoreKey, int page, int size, Long uid) {
        // 从 Redis 列表中获取需要展示知文的 ID 列表，获取 [0, size-1] 范围的元素
        List<String> idList = redis.opsForList().range(idsKey, 0, size - 1);
        // 获取 hasMore 的软缓存值，用于判断是否还有更多内容
        String hasMoreStr = redis.opsForValue().get(hasMoreKey);
        if (idList == null || idList.isEmpty()) {
            // 如果 ID 列表为空，则直接返回 null
            return null;
        }

        // 构造内容元数据（标题、内容等）的 Redis Key 列表
        List<String> itemKeys = new ArrayList<>(idList.size());
        for (String id : idList) {
            itemKeys.add("feed:item:" + id);
        }

        // 构造计数（点赞/收藏数）的 Redis Key 列表
        List<String> countKeys = new ArrayList<>(idList.size());
        for (String id : idList) {
            countKeys.add("feed:count:" + id);
        }

        // 批量获取知文元数据和计数数据
        List<String> itemJsons = redis.opsForValue().multiGet(itemKeys);
        List<String> countJsons = redis.opsForValue().multiGet(countKeys);

        // 初始化组装结果列表和缺失 ID 列表
        List<FeedItemResponse> items = new ArrayList<>(idList.size());
        List<String> missingIds = new ArrayList<>();

        // 遍历获取的内容数据
        for (int i = 0; i < idList.size(); i++) {
            String id = idList.get(i);
            // 获取对应位置的 JSON 字符串
            String ij = itemJsons != null && i < itemJsons.size() ? itemJsons.get(i) : null;
            FeedItemResponse base = null;
            if (ij != null) {
                // 使用 "NULL" 作为空占位哨兵，防止对不存在内容的穿透与击穿
                if ("NULL".equals(ij)) {
                    items.add(null);
                    continue;
                }
                try {
                    // 反序列化 JSON 为 FeedItemResponse 对象
                    base = objectMapper.readValue(ij, FeedItemResponse.class);
                } catch (Exception ignored) {}
            }
            if (base == null) {
                // 如果反序列化失败或为空，则记录该 ID 为缺失 ID
                missingIds.add(id);
            }
            items.add(base);
        }

        // 如果存在缺失的 ID，则从数据库回源查询并补全缓存
        if (!missingIds.isEmpty()) {
            for (String mid : missingIds) {
                // 将字符串 ID 转换为 Long 类型
                Long nid = Long.parseLong(mid);
                // 从数据库查询缺失的详细信息
                KnowPostDetailRow d = mapper.findDetailById(nid);
                if (d == null) {
                    // 如果数据库中也不存在该记录，则设置空占位符防止缓存穿透
                    String kNull = "feed:item:" + mid;
                    // 设置随机过期时间，防止缓存雪崩
                    redis.opsForValue().set(kNull, "NULL", Duration.ofSeconds(30 + ThreadLocalRandom.current().nextInt(31)));
                    continue;
                }
                // 解析标签数组和图片 URL 数组
                List<String> tags = parseStringArray(d.getTags());
                List<String> imgs = parseStringArray(d.getImgUrls());
                // 设置知文封面为第一张图片，如果没有图片则为 null
                String cover = imgs.isEmpty() ? null : imgs.get(0);
                // 创建 FeedItemResponse 对象，初始状态字段设置为 null
                FeedItemResponse it = new FeedItemResponse(
                        String.valueOf(d.getId()),
                        d.getTitle(),
                        d.getDescription(),
                        cover,
                        tags,
                        d.getAuthorAvatar(),
                        d.getAuthorNickname(),
                        d.getAuthorTagJson(),
                        null, // likeCount 为 null，后续会补充
                        null, // favoriteCount 为 null，后续会补充
                        null, // liked 为 null，后续会补充
                        null, // faved 为 null，后续会补充
                        null  // isTop 为 null，后续会补充
                );
                String k = "feed:item:" + mid;
                try {
                    // 序列化为 JSON 并存入 Redis
                    String j = objectMapper.writeValueAsString(it);
                    // 获取原缓存的 TTL 并设置相同的过期时间
                    Long ttl = redis.getExpire(idsKey);
                    if (ttl != null && ttl > 0) {
                        redis.opsForValue().set(k, j, Duration.ofSeconds(ttl));
                    } else {
                        redis.opsForValue().set(k, j);
                    }
                } catch (Exception ignored) {}
                // 更新 items 列表中对应位置的元素
                int idx = idList.indexOf(mid);
                if (idx >= 0) items.set(idx, it);
            }
        }

        // 处理计数数据
        List<Map<String, Long>> countVals = new ArrayList<>(idList.size());
        for (int i = 0; i < idList.size(); i++) {
            // 获取对应位置的计数 JSON 字符串
            String cj = countJsons != null && i < countJsons.size() ? countJsons.get(i) : null;
            Map<String, Long> cm = null;
            if (cj != null) {
                try {
                    // 反序列化 JSON 为 Map<String, Long>
                    cm = objectMapper.readValue(cj, new TypeReference<Map<String, Long>>() {});
                } catch (Exception ignored) {}
            }
            countVals.add(cm);
        }

        // 找出缺失计数的 ID
        List<String> needCountsIds = new ArrayList<>();
        for (int i = 0; i < idList.size(); i++) {
            if (countVals.get(i) == null) {
                needCountsIds.add(idList.get(i));
            }
        }

        // 如果存在缺失计数的 ID，则批量获取并补全缓存
        if (!needCountsIds.isEmpty()) {
            // 批量获取计数数据
            Map<String, Map<String, Long>> batch = counterService.getCountsBatch("knowpost", needCountsIds, List.of("like","fav"));

            for (String nid : needCountsIds) {
                // 获取计数，如果不存在则默认为 0
                Map<String, Long> m = batch.getOrDefault(nid, Map.of("like",0L,"fav",0L));
                String k = "feed:count:" + nid;
                try {
                    // 序列化为 JSON 并存入 Redis
                    String j = objectMapper.writeValueAsString(m);
                    // 计数片段 TTL 与 idsKey 对齐，保证片段整体一致性
                    long ttl = redis.getExpire(idsKey);
                    if (ttl > 0) {
                        redis.opsForValue().set(k, j, Duration.ofSeconds(ttl));
                    } else {
                        redis.opsForValue().set(k, j);
                    }
                } catch (Exception ignored) {}

                // 更新 countVals 列表中对应位置的元素
                int idx = idList.indexOf(nid);
                if (idx >= 0) {
                    countVals.set(idx, m);
                }
            }
        }

        // 组装最终的富集列表
        List<FeedItemResponse> enriched = new ArrayList<>(idList.size());
        for (int i = 0; i < idList.size(); i++) {
            FeedItemResponse base = items.get(i);
            if (base == null) continue;
            // 获取对应的计数数据
            Map<String, Long> m = countVals.get(i);
            // 从计数 Map 中提取点赞数和收藏数，如果不存在则默认为 0
            Long likeCount = m != null ? m.getOrDefault("like", 0L) : 0L;
            Long favoriteCount = m != null ? m.getOrDefault("fav", 0L) : 0L;
            // 用户维度状态实时计算，不落入片段缓存以避免用户数据污染
            boolean liked = uid != null && counterService.isLiked("knowpost", base.id(), uid);
            boolean faved = uid != null && counterService.isFaved("knowpost", base.id(), uid);
            // 创建富集的 FeedItemResponse 对象，包含用户维度状态
            enriched.add(new FeedItemResponse(
                    base.id(),
                    base.title(),
                    base.description(),
                    base.coverImage(),
                    base.tags(),
                    base.authorAvatar(),
                    base.authorNickname(),
                    base.tagJson(),
                    likeCount,
                    favoriteCount,
                    liked,
                    faved,
                    base.isTop()
            ));
        }

        // hasMore 优先使用软缓存值；若缺失，则以"满页"作为兜底判断
        boolean hasMore = hasMoreStr != null ? "1".equals(hasMoreStr) : (idList.size() == size);
        // 返回组装完成的 FeedPageResponse
        return new FeedPageResponse(enriched, page, size, hasMore);
    }


    /**
     * 写入页面缓存与片段缓存：
     * - pageKey：完整页面 JSON（短 TTL）
     * - idsKey：ID 列表（中 TTL）
     * - item/count：条目与计数片段（中 TTL）
     * - hasMore：软缓存，满页时缓存 true 10~20s，否则 10s
     * @param pageKey 页面缓存 Key
     * @param idsKey ID 列表 Key
     * @param hasMoreKey 软缓存 Key
     * @param page 页码
     * @param size 每页大小
     * @param rows 原始行数据
     * @param items 条目列表（计数已填充，liked/faved 为空）
     * @param hasMore 是否还有更多
     * @param frTtl 片段缓存 TTL
     * @param pageTtl 页面缓存 TTL
     */
    private void writeCaches(String pageKey, String idsKey, String hasMoreKey, int page, int size, List<KnowPostFeedRow> rows, List<FeedItemResponse> items, boolean hasMore, Duration frTtl, Duration pageTtl) {
        try {
            String json = objectMapper.writeValueAsString(new FeedPageResponse(items, page, size, hasMore));
            redis.opsForValue().set(pageKey, json, pageTtl);
        } catch (Exception ignored) {}
        List<String> idVals = new ArrayList<>();
        for (KnowPostFeedRow r : rows) idVals.add(String.valueOf(r.getId()));
        if (!idVals.isEmpty()) {
            redis.opsForList().leftPushAll(idsKey, idVals);
            redis.expire(idsKey, frTtl);
            // 软缓存 hasMore：仅在满页时缓存 true，TTL 很短
            if (idVals.size() == size && hasMore) {
                redis.opsForValue().set(hasMoreKey, "1", Duration.ofSeconds(10 + ThreadLocalRandom.current().nextInt(11)));
            } else {
                redis.opsForValue().set(hasMoreKey, hasMore ? "1" : "0", Duration.ofSeconds(10));
            }
        }
        // 页面键集合索引，用于按页面维度批量失效与清理
        redis.opsForSet().add("feed:public:pages", pageKey);
        for (FeedItemResponse it : items) {
            // 反向索引：按小时为每个内容建立“页面引用关系”，支持内容更新时快速定位受影响页面
            long hourSlot = System.currentTimeMillis() / 3600000L;
            String idxKey = "feed:public:index:" + it.id() + ":" + hourSlot;
            redis.opsForSet().add(idxKey, pageKey);
            redis.expire(idxKey, frTtl);
            try {
                String itemKey = "feed:item:" + it.id();
                String itemJson = objectMapper.writeValueAsString(it);
                redis.opsForValue().set(itemKey, itemJson, frTtl);
                String cntKey = "feed:count:" + it.id();
                Map<String, Long> cnt = Map.of("like", it.likeCount() == null ? 0L : it.likeCount(), "fav", it.favoriteCount() == null ? 0L : it.favoriteCount());
                String cntJson = objectMapper.writeValueAsString(cnt);
                redis.opsForValue().set(cntKey, cntJson, frTtl);
            } catch (Exception ignored) {}
        }
    }

    /**
     * 用页面数据修复片段缓存，避免只有页面缓存而缺少 ids/item/count 片段。
     * @param page 页面数据
     * @param idsKey ID 列表 Key
     * @param hasMoreKey 软缓存 Key
     * @param safePage 页码
     * @param safeSize 每页大小
     */
    private void repairFragmentsFromPage(FeedPageResponse page, String idsKey, String hasMoreKey, int safePage, int safeSize) {
        try {
            int baseTtl = 60;
            int jitter = ThreadLocalRandom.current().nextInt(30);
            Duration frTtl = Duration.ofSeconds(baseTtl + jitter);
            List<String> idVals = new ArrayList<>();
            for (FeedItemResponse it : page.items()) idVals.add(it.id());
            if (!idVals.isEmpty()) {
                redis.opsForList().leftPushAll(idsKey, idVals);
                redis.expire(idsKey, frTtl);
                boolean hasMore = page.hasMore();
                if (idVals.size() == safeSize && hasMore) {
                    redis.opsForValue().set(hasMoreKey, "1", Duration.ofSeconds(10 + ThreadLocalRandom.current().nextInt(11)));
                } else {
                    redis.opsForValue().set(hasMoreKey, hasMore ? "1" : "0", Duration.ofSeconds(10));
                }
            }
            // 片段修复时也补齐反向索引，保持与 idsKey 一致的小时分片
            long hourSlot = System.currentTimeMillis() / 3600000L;
            for (FeedItemResponse it : page.items()) {
                String itemKey = "feed:item:" + it.id();
                String cntKey = "feed:count:" + it.id();
                String idxKey = "feed:public:index:" + it.id() + ":" + hourSlot;
                try {
                    String itemJson = objectMapper.writeValueAsString(it);
                    redis.opsForValue().set(itemKey, itemJson, frTtl);
                    Map<String, Long> cnt = Map.of("like", it.likeCount() == null ? 0L : it.likeCount(), "fav", it.favoriteCount() == null ? 0L : it.favoriteCount());
                    String cntJson = objectMapper.writeValueAsString(cnt);
                    redis.opsForValue().set(cntKey, cntJson, frTtl);
                } catch (Exception ignored) {}
                // 建立反向索引，便于内容更新时精准失效页面缓存
                redis.opsForSet().add(idxKey, cacheKey(safePage, safeSize));
                redis.expire(idxKey, frTtl);
            }
            log.info("feed.public fragments repaired idsKey={}", idsKey);
        } catch (Exception ignored) {}
    }

    /**
     * 生成“我的发布”列表的缓存 Key（用户维度）。
     * @param userId 用户 ID
     * @param page 页码
     * @param size 每页大小
     * @return Redis 页面缓存 Key
     */
    private String myCacheKey(long userId, int page, int size) {
        return "feed:mine:" + userId + ":" + size + ":" + page;
    }

    /**
     * 获取当前用户自己发布的知文列表（按发布时间倒序）。
     * 缓存策略：本地 Caffeine + Redis 页面缓存（TTL 更短）。
     * 返回的每条目包含 isTop 字段以表示是否置顶。
     * @param userId 当前用户 ID
     * @param page 页码（≥1）
     * @param size 每页数量（1~50）
     * @return 带分页信息的个人发布列表
     */
    @Override
    public FeedPageResponse getMyPublished(long userId, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 50);
        int safePage = Math.max(page, 1);
        String key = myCacheKey(userId, safePage, safeSize);

        FeedPageResponse local = feedMineCache.getIfPresent(key);
        if (local != null) {
            hotKey.record(key);
            maybeExtendTtlMine(key);
            log.info("feed.mine source=local key={} page={} size={} user={}", key, safePage, safeSize, userId);
            return local;
        }

        String cached = redis.opsForValue().get(key);
        if (cached != null) {
            try {
                FeedPageResponse cachedResp = objectMapper.readValue(cached, FeedPageResponse.class);
                boolean hasCounts = cachedResp.items() != null && cachedResp.items().stream()
                        .allMatch(it -> it.likeCount() != null && it.favoriteCount() != null);
                if (hasCounts) {
                    // 覆盖 liked/faved，确保老缓存也能返回用户维度状态
                    feedMineCache.put(key, cachedResp);
                    hotKey.record(key);
                    maybeExtendTtlMine(key);
                    log.info("feed.mine source=page key={} page={} size={} user={}", key, safePage, safeSize, userId);
                List<FeedItemResponse> enriched = enrich(cachedResp.items(), userId);
                return new FeedPageResponse(enriched, cachedResp.page(), cachedResp.size(), cachedResp.hasMore());
            }
            } catch (Exception ignored) {}
        }

        int offset = (safePage - 1) * safeSize;
        List<KnowPostFeedRow> rows = mapper.listMyPublished(userId, safeSize + 1, offset);
        boolean hasMore = rows.size() > safeSize;
        if (hasMore) rows = rows.subList(0, safeSize);

        List<FeedItemResponse> items = mapRowsToItems(rows, userId, true);

        FeedPageResponse resp = new FeedPageResponse(items, safePage, safeSize, hasMore);
        try {
            String json = objectMapper.writeValueAsString(resp);
            int baseTtl = 30; // 用户维度列表缓存更短
            int jitter = ThreadLocalRandom.current().nextInt(20);
            redis.opsForValue().set(key, json, Duration.ofSeconds(baseTtl + jitter));
            feedMineCache.put(key, resp);
            hotKey.record(key);
        } catch (Exception ignored) {}
        log.info("feed.mine source=db key={} page={} size={} user={} hasMore={}", key, safePage, safeSize, userId, hasMore);
        return resp;
    }

    /**
     * 解析 JSON 数组字符串为 List<String>。
     * @param json JSON 数组字符串
     * @return 字符串列表；解析失败或空字符串返回空列表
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
     * 将数据库行映射为响应条目。
     * 计数通过计数服务填充；liked/faved 按需计算；isTop 仅在个人列表返回。
     * @param rows 查询结果行
     * @param userIdNullable 当前用户 ID（可空）
     * @param includeIsTop 是否在响应中包含 isTop
     * @return 条目列表
     */
    private List<FeedItemResponse> mapRowsToItems(List<KnowPostFeedRow> rows, Long userIdNullable, boolean includeIsTop) {
        List<FeedItemResponse> items = new ArrayList<>(rows.size());
        for (KnowPostFeedRow r : rows) {
            List<String> tags = parseStringArray(r.getTags());
            List<String> imgs = parseStringArray(r.getImgUrls());
            String cover = imgs.isEmpty() ? null : imgs.get(0);
            Map<String, Long> counts = counterService.getCounts("knowpost", String.valueOf(r.getId()), List.of("like", "fav"));
            Long likeCount = counts.getOrDefault("like", 0L);
            Long favoriteCount = counts.getOrDefault("fav", 0L);
            Boolean liked = userIdNullable != null && counterService.isLiked("knowpost", String.valueOf(r.getId()), userIdNullable);
            Boolean faved = userIdNullable != null && counterService.isFaved("knowpost", String.valueOf(r.getId()), userIdNullable);
            Boolean isTop = includeIsTop ? r.getIsTop() : null;
            items.add(new FeedItemResponse(
                    String.valueOf(r.getId()),
                    r.getTitle(),
                    r.getDescription(),
                    cover,
                    tags,
                    r.getAuthorAvatar(),
                    r.getAuthorNickname(),
                    r.getAuthorTagJson(),
                    likeCount,
                    favoriteCount,
                    liked,
                    faved,
                    isTop
            ));
        }
        return items;
    }

    /**
     * 根据热点级别动态延长公共页面缓存 TTL。
     * @param key 页面缓存 Key
     */
    private void maybeExtendTtlPublic(String key) {
        int baseTtl = 60;
        int target = hotKey.ttlForPublic(baseTtl, key);
        Long currentTtl = redis.getExpire(key);
        if (currentTtl < target) {
            redis.expire(key, Duration.ofSeconds(target));
        }
    }

    /**
     * 根据热点级别动态延长“我的发布”页面缓存 TTL。
     * @param key 页面缓存 Key
     */
    private void maybeExtendTtlMine (String key) {
        int baseTtl = 30;
        int target = hotKey.ttlForMine(baseTtl, key);
        Long currentTtl = redis.getExpire(key);
        if (currentTtl < target) {
            redis.expire(key, Duration.ofSeconds(target));
        }
    }
}
