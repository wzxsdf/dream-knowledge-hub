package jsu.weizixuan.firstdream.module.relation.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import jsu.weizixuan.firstdream.module.relation.event.RelationEvent;
import jsu.weizixuan.firstdream.module.relation.mapper.OutboxMapper;
import jsu.weizixuan.firstdream.module.relation.mapper.RelationMapper;
import jsu.weizixuan.firstdream.module.relation.outbox.OutboxEventProducer;
import jsu.weizixuan.firstdream.module.relation.service.RelationService;
import jsu.weizixuan.firstdream.module.user.mapper.UserMapper;
import jsu.weizixuan.firstdream.module.user.pojo.entity.User;
import jsu.weizixuan.firstdream.module.user.pojo.vo.ProfileResponse;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntFunction;

/**
 * 关系服务实现。
 * 设计要点：
 * - 写路径：关注/取消关注经 Lua 令牌桶限流后入库，并以 Outbox 事件异步驱动粉丝表更新与缓存维护；
 * - 读路径：优先读取 Redis ZSet（关注/粉丝）并按需回填，支持偏移与游标两种分页；大V用户启用本地 Top 缓存；
 * - 计数：用户维度计数（关注/粉丝等）通过独立服务维护，阈值判断如“大V”基于 SDS 段值；
 * - 并发与一致性：回填后设置短 TTL，降低陈旧风险；Outbox 事件消费者提供幂等与去重保障。
 */
@Service
public class RelationServiceImpl implements RelationService {
    private final RelationMapper mapper;
    private final OutboxMapper outboxMapper;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> tokenScript;
    private final ObjectMapper objectMapper;
    private final Cache<Long, List<Long>> flwsTopCache;
    private final Cache<Long, List<Long>> fansTopCache;
    private final UserMapper userMapper;
    private final OutboxEventProducer outboxEventProducer;
    

    /**
     * 关系服务实现构造函数。
     * @param mapper 关系表数据访问
     * @param outboxMapper Outbox 事件写入访问
     * @param redis Redis 客户端
     * @param objectMapper JSON 序列化器
     */
    public RelationServiceImpl(RelationMapper mapper,
                               OutboxMapper outboxMapper,
                               StringRedisTemplate redis,
                               ObjectMapper objectMapper,
                               UserMapper userMapper,
                               OutboxEventProducer outboxEventProducer) {
        this.mapper = mapper;
        this.outboxMapper = outboxMapper;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.tokenScript = new DefaultRedisScript<>();
        this.tokenScript.setResultType(Long.class);
        this.tokenScript.setScriptText(TOKEN_BUCKET_LUA);
        this.flwsTopCache = Caffeine.newBuilder().maximumSize(1000).expireAfterWrite(Duration.ofMinutes(10)).build();
        this.fansTopCache = Caffeine.newBuilder().maximumSize(1000).expireAfterWrite(Duration.ofMinutes(10)).build();
        this.userMapper = userMapper;
        this.outboxEventProducer = outboxEventProducer;
    }

    /**
     * 关注操作，限流通过令牌桶，并写入 Outbox 以异步构建缓存与粉丝表。
     * @param fromUserId 发起关注的用户ID
     * @param toUserId 被关注的用户ID
     * @return 是否关注成功
     */
    @Override
    @Transactional
    public boolean follow(long fromUserId, long toUserId) {
        // Lua 脚本令牌桶限流
        Long ok = redis.execute(tokenScript, List.of("rl:follow:" + fromUserId), "100", "1");
        if (ok == null || ok == 0L) {
            return false;
        }

        long id = ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
        int inserted = mapper.insertFollowing(id, fromUserId, toUserId, 1);

        if (inserted > 0) {
            try {
                Long outId = ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
                String payload = objectMapper.writeValueAsString(new RelationEvent("FollowCreated", fromUserId, toUserId, id));
                outboxMapper.insert(outId, "following", id, "FollowCreated", payload);
                outboxEventProducer.publish(payload);
            } catch (Exception ignored) {

            }

            return true;
        }
        return false;
    }

    /**
     * 取消关注操作，并写入 Outbox 事件。
     * @param fromUserId 发起取消关注的用户ID
     * @param toUserId 被取消关注的用户ID
     * @return 是否取消成功
     */
    @Override
    @Transactional
    public boolean unfollow(long fromUserId, long toUserId) {
        int updated = mapper.cancelFollowing(fromUserId, toUserId);
        if (updated > 0) {
            try {
                Long outId = ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
                String payload = objectMapper.writeValueAsString(new RelationEvent("FollowCanceled", fromUserId, toUserId, null));
                outboxMapper.insert(outId, "following", null, "FollowCanceled", payload);
                outboxEventProducer.publish(payload);
            } catch (Exception ignored) {}
            return true;
        }
        return false;
    }

    /**
     * 判断是否已关注。
     * @param fromUserId 关注发起者
     * @param toUserId 被关注者
     * @return 是否已关注
     */
    @Override
    public boolean isFollowing(long fromUserId, long toUserId) {
        return mapper.existsFollowing(fromUserId, toUserId) > 0;
    }

    /**
     * 获取关注列表（偏移分页），优先读取 Redis ZSet，未命中时回填并设置 TTL。
     * @param userId 用户ID
     * @param limit 返回数量上限
     * @param offset 偏移量
     * @return 关注的用户ID列表
     */
    @Override
    public List<Long> following(long userId, int limit, int offset) {
        String key = "uf:flws:" + userId;
        return getListWithOffset(
                key,
                offset,
                limit,
                need -> mapper.listFollowingRows(userId, need, 0),
                "toUserId",
                "createdAt",
                flwsTopCache,
                userId
        );
    }

    /**
     * 获取粉丝列表（偏移分页），ZSet 优先，DB 回填并设置 TTL。
     * @param userId 用户ID
     * @param limit 返回数量上限
     * @param offset 偏移量
     * @return 粉丝用户ID列表
     */
    @Override
    public List<Long> followers(long userId, int limit, int offset) {
        String key = "uf:fans:" + userId;
        return getListWithOffset(
                key,
                offset,
                limit,
                need -> mapper.listFollowerRows(userId, need, 0),
                "fromUserId",
                "createdAt",
                fansTopCache,
                userId
        );
    }

    /**
     * 查询双方关系状态。
     * @param userId 当前用户ID
     * @param otherUserId 对方用户ID
     * @return 三态关系：following/followedBy/mutual
     */
    @Override
    public Map<String, Boolean> relationStatus(long userId, long otherUserId) {
        boolean following = isFollowing(userId, otherUserId);
        boolean followedBy = isFollowing(otherUserId, userId);
        boolean mutual = following && followedBy;
        Map<String, Boolean> m = new LinkedHashMap<>();
        m.put("following", following);
        m.put("followedBy", followedBy);
        m.put("mutual", mutual);
        return m;
    }

    /**
     * 游标分页获取关注列表，按创建时间倒序基于 ZSet 分数。
     * @param userId 用户ID
     * @param limit 返回数量上限
     * @param cursor 上一页末条的分数（毫秒时间戳），为空代表第一页
     * @return 关注的用户ID列表
     */
    @Override
    public List<Long> followingCursor(long userId, int limit, Long cursor) {
        String key = "uf:flws:" + userId;
        return getListWithCursor(
                key,
                limit,
                cursor,
                need -> mapper.listFollowingRows(userId, need, 0),
                "toUserId",
                "createdAt"
        );
    }

    /**
     * 游标分页获取粉丝列表。
     * @param userId 用户ID
     * @param limit 返回数量上限
     * @param cursor 上一页末条的分数（毫秒时间戳），为空代表第一页
     * @return 粉丝用户ID列表
     */
    @Override
    public List<Long> followersCursor(long userId, int limit, Long cursor) {
        String key = "uf:fans:" + userId;
        return getListWithCursor(
                key,
                limit,
                cursor,
                need -> mapper.listFollowerRows(userId, need, 0),
                "fromUserId",
                "createdAt"
        );
    }

    /**
     * 获取关注列表（资料视图），支持偏移或游标分页。
     * @param userId 用户ID
     * @param limit 返回数量上限
     * @param offset 偏移量（当cursor为空时生效）
     * @param cursor 游标（毫秒时间戳）
     * @return 关注用户的资料视图列表
     */
    @Override
    public List<ProfileResponse> followingProfiles(long userId, int limit, int offset, Long cursor) {
        List<Long> ids = cursor != null ? followingCursor(userId, limit, cursor)
                                        : following(userId, limit, offset);
        return toProfiles(ids);
    }

    /**
     * 获取粉丝列表（资料视图），支持偏移或游标分页。
     * @param userId 用户ID
     * @param limit 返回数量上限
     * @param offset 偏移量（当cursor为空时生效）
     * @param cursor 游标（毫秒时间戳）
     * @return 粉丝用户的资料视图列表
     */
    @Override
    public List<ProfileResponse> followersProfiles(long userId, int limit, int offset, Long cursor) {
        List<Long> ids = cursor != null ? followersCursor(userId, limit, cursor)
                                        : followers(userId, limit, offset);
        return toProfiles(ids);
    }

    /**
     * 将用户 ID 列表映射为资料视图列表（批量查询并保持输入顺序）。
     *
     * 实现策略：
     * 1. 批量查询：一次性查询所有用户，避免N+1问题
     * 2. 建立索引：构建ID->User的Map，支持快速查找
     * 3. 顺序保持：按输入ID顺序遍历，确保返回顺序与请求一致
     * 4. 容错处理：用户不存在时跳过，避免中断整体流程
     *
     * @param ids 用户ID列表
     * @return 用户资料视图列表
     */
    private List<ProfileResponse> toProfiles(List<Long> ids) {
        // 空值校验：空列表直接返回，避免无效查询
        if (ids == null || ids.isEmpty()) return List.of();

        // 批量查询：一次SQL查询获取所有用户信息
        List<User> users = userMapper.listByIds(ids);

        // 构建索引：将List转为Map，支持O(1)时间复杂度的查找
        Map<Long, User> m = new LinkedHashMap<>(users.size());
        for (User u : users) m.put(u.getId(), u);

        // 按输入顺序组装结果：保持分页顺序的一致性
        List<ProfileResponse> out = new ArrayList<>(ids.size());
        for (Long id : ids) {
            User u = m.get(id);
            // 容错处理：用户可能被删除，跳过而非抛出异常
            if (u == null) continue;
            out.add(new ProfileResponse(u.getId(), u.getNickname(), u.getAvatar(), u.getBio(), u.getZgId(), u.getGender(), u.getBirthday(), u.getSchool(), u.getPhone(), u.getEmail(), u.getTagsJson()));
        }
        return out;
    }

    /**
     * 判断是否为大V（基于 followers 计数阈值）。
     *
     * SDS结构说明：用户计数采用Simple Dynamic Struct，固定5段×4字节
     * - 段1（0-3字节）：关注数
     * - 段2（4-7字节）：粉丝数 ← 本方法读取此段
     * - 段3（8-11字节）：发文数
     * - 段4（12-15字节）：获赞数
     * - 段5（16-19字节）：获藏数
     *
     * 大端编码：高位字节在前，例如 0x0007A120 表示 500,000
     *
     * @param userId 用户ID
     * @return 是否为大V（粉丝数 ≥ 500,000）
     */
    private boolean isBigV(long userId) {
        // 从Redis读取原始SDS字节数组
        byte[] raw = redis.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(("ucnt:" + userId).getBytes(StandardCharsets.UTF_8)));

        // 数据校验：SDS结构异常（缺失或长度不足）时判定为非大V
        if (raw == null || raw.length < 20) return false;

        // 解码粉丝数：从段2（偏移8字节）读取4字节，按大端序拼接为long
        long n = 0;
        int off = 2 * 4; // 段2的起始偏移
        for (int i = 0; i < 4; i++) n = (n << 8) | (raw[off + i] & 0xFFL);

        // 阈值判定：粉丝数达到50万视为大V
        return n >= 500_000L;
    }

    /**
     * 偏移分页读取：优先命中 ZSet，未命中时从 DB 回填并设置 TTL；大V用户维护本地 Top 缓存以降低冷启动开销。
     *
     * 多级缓存策略：
     * 1. L1缓存（Redis ZSet）：按时间戳倒序，支持range分页，2小时TTL
     * 2. L2缓存（Local Cache）：仅大V用户，缓存Top 500，10分钟过期
     * 3. L3数据源（MySQL）：缓存全空时回填，写入Redis并设置TTL
     *
     * @param key Redis ZSet键（uf:flws:{userId} 或 uf:fans:{userId}）
     * @param offset 偏移量
     * @param limit 返回数量上限
     * @param rowsFetcher DB回填函数，返回用户ID→行数据的映射
     * @param idField 行数据中的用户ID字段名
     * @param tsField 行数据中的时间戳字段名
     * @param localCache 本地缓存（可为null）
     * @param userId 用户ID（用于大V判断和本地缓存键）
     * @return 用户ID列表
     */
    private List<Long> getListWithOffset(
            String key,
            int offset,
            int limit,
            IntFunction<Map<Long, Map<String, Object>>> rowsFetcher,
            String idField,
            String tsField,
            Cache<Long, List<Long>> localCache,
            long userId
    ) {
        // 【L1缓存命中】直接返回Redis ZSet中的分页数据
        Set<String> cached = redis.opsForZSet().reverseRange(key, offset, offset + limit - 1L);
        if (cached != null && !cached.isEmpty()) {
            return toLongList(cached);
        }

        // 【L2缓存命中】大V用户的本地Top缓存，减少冷回源开销
        List<Long> top = localCache != null ? localCache.getIfPresent(userId) : null;
        if (top != null && !top.isEmpty()) {
            int from = Math.min(offset, top.size());
            int to = Math.min(offset + limit, top.size());
            return new ArrayList<>(top.subList(from, to));
        }

        // 【L3数据源回填】缓存未命中，从MySQL读取数据并回填Redis
        int need = Math.max(1, limit + offset); // 计算需要回填的数据量（考虑偏移）
        Map<Long, Map<String, Object>> rows = rowsFetcher.apply(Math.min(need, 1000)); // 限制最大回填1000条
        if (rows != null && !rows.isEmpty()) {
            // 回填Redis ZSet：将DB行数据按时间戳作为分数写入ZSet
            fillZSet(key, rows, idField, tsField, null);
            // 设置过期时间：2小时后自动失效，避免数据过于陈旧
            redis.expire(key, Duration.ofHours(2));

            // 【L2缓存预热】大V用户同时更新本地缓存，下次访问直接命中
            if (localCache != null && isBigV(userId)) {
                maybeUpdateTopCache(userId, key, localCache);
            }

            // 【二次读取】回填后重新执行range查询，确保返回正确分页数据
            Set<String> filled = redis.opsForZSet().reverseRange(key, offset, offset + limit - 1L);
            return filled == null ? Collections.emptyList() : toLongList(filled);
        }

        // 【空结果】DB中无数据，返回空列表
        return Collections.emptyList();
    }

    /**
     * 游标分页读取：按分数（毫秒时间戳）倒序读取；未命中时回填满足所需范围的数据并继续读取。
     *
     * 游标分页优势：
     * - 深度分页性能：offset过深时性能不会下降（DB无skip）
     * - 实时一致性：新数据插入不影响历史游标翻页
     * - 去重能力：基于时间戳的游标天然避免重复读取
     *
     * @param key Redis ZSet键
     * @param limit 返回数量上限
     * @param cursor 游标值（上一页最后一条的时间戳），首次查询为null
     * @param rowsFetcher DB回填函数
     * @param idField 行数据中的用户ID字段名
     * @param tsField 行数据中的时间戳字段名
     * @return 用户ID列表
     */
    private List<Long> getListWithCursor(String key,
                                         int limit,
                                         Long cursor,
                                         IntFunction<Map<Long, Map<String, Object>>> rowsFetcher,
                                         String idField,
                                         String tsField) {
        // 计算查询范围：首次查询用正无穷，后续用上次游标值
        double max = cursor == null ? Double.POSITIVE_INFINITY : cursor.doubleValue();

        // 【L1缓存命中】按分数范围查询，获取小于游标值的前N条
        Set<String> cached = redis.opsForZSet().reverseRangeByScore(key, max, Double.NEGATIVE_INFINITY, 0, limit);
        if (cached != null && !cached.isEmpty()) {
            return toLongList(cached);
        }

        // 【L3数据源回填】缓存未命中，从MySQL读取数据
        int need = Math.max(limit, 100); // 至少回填100条，提高后续命中率
        Map<Long, Map<String, Object>> rows = rowsFetcher.apply(Math.min(need, 1000));
        if (rows != null && !rows.isEmpty()) {
            // 回填ZSet：仅填充不高于游标的记录（避免无效数据）
            fillZSet(key, rows, idField, tsField, cursor);
            redis.expire(key, Duration.ofHours(2));

            // 【二次读取】回填后重新执行游标查询
            Set<String> filled = redis.opsForZSet().reverseRangeByScore(key, max, Double.NEGATIVE_INFINITY, 0, limit);
            return filled == null ? Collections.emptyList() : toLongList(filled);
        }

        // 【空结果】DB中无数据，返回空列表
        return Collections.emptyList();
    }

    /**
     * 将行数据填充至 ZSet：分值为创建时间戳；若提供游标则只填充不高于游标的记录。
     *
     * ZSet数据结构：
     * - Member: 用户ID（字符串形式）
     * - Score: 创建时间戳（毫秒，倒序排列）
     *
     * 填充策略：
     * - 时间作为分数：天然支持按时间倒序排序
     * - 游标过滤：仅填充符合游标范围的记录，减少无效数据
     * - 批量写入：利用Redis pipeline提升性能
     *
     * @param key ZSet键
     * @param rows 行数据映射（聚合ID → 行字段映射）
     * @param idField 用户ID字段名（toUserId 或 fromUserId）
     * @param tsField 时间戳字段名
     * @param cursor 游标值（非null时仅填充 ≤ 游标的记录）
     */
    private void fillZSet(String key,
                          Map<Long, Map<String, Object>> rows,
                          String idField,
                          String tsField,
                          Long cursor) {
        for (Map<String, Object> r : rows.values()) {
            // 提取用户ID和时间戳字段
            Object idObj = r.get(idField);
            Object tsObj = r.get(tsField);

            // 数据校验：跳过字段缺失的记录
            if (idObj == null || tsObj == null) continue;

            // 转换时间戳为分数（毫秒）
            long score = tsScore(tsObj);

            // 游标过滤：游标分页时仅填充有效范围
            if (cursor == null || score <= cursor) {
                redis.opsForZSet().add(key, String.valueOf(idObj), score);
            }
        }
    }

    /**
     * 将多类型时间对象统一转换为毫秒分值。
     *
     * 支持类型：
     * - java.sql.Timestamp：MyBatis查询timestamp字段返回
     * - java.util.Date：通用日期类型
     * - 兜底逻辑：异常时使用当前时间
     *
     * @param tsObj 时间对象（Timestamp 或 Date）
     * @return 毫秒时间戳
     */
    private long tsScore(Object tsObj) {
        // 处理JDBC返回的Timestamp类型
        if (tsObj instanceof Timestamp ts) {
            return ts.getTime();
        }
        // 处理通用Date类型
        if (tsObj instanceof Date d) {
            return d.getTime();
        }
        // 兜底：类型异常时使用当前时间，避免抛出异常
        return System.currentTimeMillis();
    }

    /**
     * 将字符串集合按原顺序映射为长整型列表。
     *
     * 场景：Redis ZSet返回的member是字符串形式，需要转换为Long类型的用户ID
     *
     * @param set 字符串集合（来自Redis ZSet.range*方法的返回值）
     * @return 长整型列表
     */
    private List<Long> toLongList(Set<String> set) {
        List<Long> out = new ArrayList<>(set.size());
        for (String s : set) out.add(Long.valueOf(s));
        return out;
    }

    /**
     * 更新本地 Top 缓存：大V 用户仅缓存前 500 名，减少频繁回源与排序成本。
     *
     * 本地缓存策略：
     * - 触发条件：仅针对大V用户（isBigV判断）
     * - 缓存容量：Top 500（大多数用户的关注/粉丝列表不会超过500）
     * - 过期时间：10分钟（Caffeine配置）
     * - 性能优势：本地缓存访问速度远快于Redis，降低Redis压力
     *
     * @param userId 用户ID
     * @param key Redis ZSet键
     * @param cache 本地缓存实例（Caffeine Cache）
     */
    private void maybeUpdateTopCache(long userId, String key, Cache<Long, List<Long>> cache) {
        // 从Redis读取Top 500数据（按分数倒序）
        Set<String> allSet = redis.opsForZSet().reverseRange(key, 0, 499);

        // 数据校验：Redis无数据时跳过缓存更新
        if (allSet == null || allSet.isEmpty()) return;

        // 转换为Long列表并写入本地缓存
        List<Long> all = new ArrayList<>(allSet.size());
        for (String s : allSet) all.add(Long.valueOf(s));
        cache.put(userId, all);
    }

    /**
     * 令牌桶限流Lua脚本。
     * 功能：基于令牌桶算法实现限流，每秒恢复指定数量的令牌，支持动态容量与速率配置。
     * 参数：KEYS[1]-限流键；ARGV[1]-桶容量；ARGV[2]-令牌恢复速率（每秒）
     * 返回：1-允许通过；0-拒绝请求
     */
    private static final String TOKEN_BUCKET_LUA = """
            -- 获取限流键、容量和速率参数
            local key = KEYS[1]
            local capacity = tonumber(ARGV[1])
            local rate = tonumber(ARGV[2])

            -- 获取当前时间戳（秒）
            local now = redis.call('TIME')[1]

            -- 获取上次刷新时间和当前令牌数
            local last = redis.call('HGET', key, 'last')
            local tokens = redis.call('HGET', key, 'tokens')

            -- 首次访问时初始化：使用当前时间，令牌数填满容量
            if not last then last = now; tokens = capacity end

            -- 计算距离上次访问经过的时间（秒）
            local elapsed = tonumber(now) - tonumber(last)

            -- 根据经过时间计算应恢复的令牌数
            local add = elapsed * rate

            -- 令牌数不能超过容量上限
            tokens = math.min(capacity, tonumber(tokens) + add)

            -- 令牌不足时：更新状态并拒绝请求
            if tokens < 1 then redis.call('HSET', key, 'last', now); redis.call('HSET', key, 'tokens', tokens); return 0 end

            -- 令牌充足时：扣除1个令牌，更新状态
            tokens = tokens - 1
            redis.call('HSET', key, 'last', now)
            redis.call('HSET', key, 'tokens', tokens)

            -- 设置过期时间60秒，避免冷数据堆积
            redis.call('PEXPIRE', key, 60000)

            -- 允许请求通过
            return 1
            """;
}
