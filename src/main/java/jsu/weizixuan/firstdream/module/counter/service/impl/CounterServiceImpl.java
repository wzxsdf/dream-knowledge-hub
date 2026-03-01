package jsu.weizixuan.firstdream.module.counter.service.impl;


import jsu.weizixuan.firstdream.module.counter.event.CounterEvent;
import jsu.weizixuan.firstdream.module.counter.event.CounterEventProducer;
import jsu.weizixuan.firstdream.module.counter.schema.BitmapShard;
import jsu.weizixuan.firstdream.module.counter.schema.CounterKeys;
import jsu.weizixuan.firstdream.module.counter.schema.CounterSchema;
import jsu.weizixuan.firstdream.module.counter.service.CounterService;
import org.redisson.api.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 内容实体计数服务实现（位图事实 + 事件聚合 + SDS 汇总）。
 *
 * <p>职责：</p>
 * - 位图原子切换并产出计数事件（幂等）；
 * - 读取汇总计数（SDS），异常时基于位图分片重建；
 * - 批量读取优化与“是否点赞/收藏”判定。
 */
@Service
public class CounterServiceImpl implements CounterService {

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> toggleScript;
    private final CounterEventProducer eventProducer;
    private final ApplicationEventPublisher eventPublisher;
    private final RedissonClient redisson;
    @Value("${counter.rebuild.lock.ttl-ms:5000}")
    private long lockTtlMs;
    @Value("${counter.rebuild.rate.permits:3}")
    private int ratePermits;
    @Value("${counter.rebuild.rate.window-seconds:10}")
    private int rateWindowSeconds;
    @Value("${counter.rebuild.backoff.base-ms:500}")
    private long backoffBaseMs;
    @Value("${counter.rebuild.backoff.max-ms:30000}")
    private long backoffMaxMs;

    public CounterServiceImpl(StringRedisTemplate redis, CounterEventProducer eventProducer, ApplicationEventPublisher eventPublisher, RedissonClient redisson) {
        this.redis = redis;
        this.eventProducer = eventProducer;
        this.eventPublisher = eventPublisher;
        this.redisson = redisson;
        this.toggleScript = new DefaultRedisScript<>();
        this.toggleScript.setResultType(Long.class);
        // 位图状态原子切换，仅在状态变化时返回 1
        this.toggleScript.setScriptText(TOGGLE_LUA);
    }

    /**
     * 点赞：位图原子置位，仅当状态从未点赞→已点赞时返回 true。
     * 同步路径完成事实层更新后产出增量事件，异步聚合到计数快照。
     * @param entityType 实体类型
     * @param entityId 实体 ID
     * @param userId 用户 ID
     * @return 是否发生状态变化（幂等）
     */
    @Override
    public boolean like(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "like", CounterSchema.IDX_LIKE, true);
    }

    /**
     * 取消点赞：位图原子清零，仅当状态从已点赞→未点赞时返回 true。
     * 产出增量事件（delta=-1），异步聚合到计数快照。
     */
    @Override
    public boolean unlike(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "like", CounterSchema.IDX_LIKE, false);
    }

    /**
     * 收藏：位图原子置位，并产出增量事件（delta=+1）。
     */
    @Override
    public boolean fav(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "fav", CounterSchema.IDX_FAV, true);
    }

    /**
     * 取消收藏：位图原子清零，并产出增量事件（delta=-1）。
     */
    @Override
    public boolean unfav(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "fav", CounterSchema.IDX_FAV, false);
    }

    /**
     * 位图状态切换：仅在状态变化时返回成功，并产出增量事件。
     * @param etype 实体类型
     * @param eid 实体 ID
     * @param uid 用户 ID
     * @param metric 指标名称（like/fav）
     * @param idx 指标索引（用于 SDS 固定结构定位）
     * @param add 是否置位（true=添加，false=移除）
     */
    private boolean toggle(String etype, String eid, long uid, String metric, int idx, boolean add) {
        // 固定分片定位：按用户ID映射到 chunk 与分片内 bit 偏移，避免单键膨胀与热点
        long chunk = BitmapShard.chunkOf(uid);
        // 分片内位偏移
        long bit = BitmapShard.bitOf(uid);
        String bmKey = CounterKeys.bitmapKey(metric, etype, eid, chunk);
        List<String> keys = List.of(bmKey);
        List<String> args = List.of(String.valueOf(bit), add ? "add" : "remove");
        Long changed = redis.execute(toggleScript, keys, args.toArray());
        boolean ok = changed == 1L;
        if (ok) {
            int delta = add ? 1 : -1;
            // 产出计数事件（异步聚合），分区按实体维度保证同实体事件顺序
            eventProducer.publish(CounterEvent.of(etype, eid, metric, idx, uid, delta));
            // 本地事件：触发缓存失效/旁路更新等快速路径
            eventPublisher.publishEvent(CounterEvent.of(etype, eid, metric, idx, uid, delta));
        }
        return ok;
    }

    /**
     * 获取实体计数汇总（SDS）。
     * 若缺失或结构异常则触发基于位图的事实重建，并清理对应聚合字段。
     */
    @Override
    public Map<String, Long> getCounts(String entityType, String entityId, List<String> metrics) {
        // 构建SDS（结构化数据存储）的Redis键
        String sdsKey = CounterKeys.sdsKey(entityType, entityId);
        // 计算预期的SDS数据长度：字段数量 × 每个字段字节数（4字节）
        int expectedLen = CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE;
        // SDS 固定结构：按大端 32 位编码
        byte[] raw = getRaw(sdsKey);
        // 判断是否需要重建：数据为空或长度不符合预期
        boolean needRebuild = (raw == null || raw.length != expectedLen);

        // 初始化结果映射，保持插入顺序
        Map<String, Long> result = new LinkedHashMap<>();

        if (needRebuild) {
            // 限流与指数退避：避免在热点实体上触发重建风暴
            // 检查是否处于指数退避期，如果是则直接返回0计数
            if (inBackoff(entityType, entityId)) {
                for (String m : metrics) {
                    result.put(m, 0L);
                }
                return result;
            }

            // 检查是否通过限流器验证，未通过则增加退避级别
            if (!allowedByRateLimiter(entityType, entityId)) {
                escalateBackoff(entityType, entityId);
                for (String m : metrics) {
                    result.put(m, 0L);
                }
                return result;
            }

            // 创建分布式锁的键
            String lockKey = String.format("lock:sds-rebuild:%s:%s", entityType, entityId);

            // 获取Redisson分布式锁
            RLock lock = redisson.getLock(lockKey);
            boolean locked = false;

            try {
                // 使用 Redisson 看门狗机制：不指定租期，自动续约（由 Redisson 的 lockWatchdogTimeout 控制）
                // 尝试立即获取锁，不等待（0L超时）
                locked = lock.tryLock(0L, TimeUnit.MILLISECONDS);
                if (!locked) {
                    // 获取锁失败，增加退避级别
                    escalateBackoff(entityType, entityId);
                    for (String m : metrics) {
                        result.put(m, 0L);
                    }
                    return result;
                }
                // 依据位图分片统计真实计数（仅由持锁者执行重建）
                byte[] newSds = new byte[expectedLen];
                // 记录需要重建的字段，用于后续清理聚合桶
                List<String> rebuildFields = new ArrayList<>();
                for (String m : metrics) {
                    // 根据指标名获取对应的索引位置
                    Integer idx = CounterSchema.NAME_TO_IDX.get(m);
                    if (idx == null) {
                        continue;
                    }
                    // 通过管道化方式统计位图分片中的位数量
                    long sum = bitCountShardsPipelined(m, entityType, entityId);
                    // 将统计结果写入SDS的对应位置（大端序32位整型）
                    writeInt32BE(newSds, idx * CounterSchema.FIELD_SIZE, sum);
                    result.put(m, sum);
                    // 记录重建的字段索引，用于后续清理聚合桶
                    rebuildFields.add(String.valueOf(idx));
                }
                // 将重建的SDS数据写回Redis
                setRaw(sdsKey, newSds);
                if (!rebuildFields.isEmpty()) {
                    // 获取聚合键，清理对应的聚合桶，避免重复加算
                    String aggKey = CounterKeys.aggKey(entityType, entityId);
                    redis.opsForHash().delete(aggKey, rebuildFields.toArray());
                }
                // 重建成功后重置退避状态
                resetBackoff(entityType, entityId);
            } catch (InterruptedException ie) {
                // 处理线程中断异常
                Thread.currentThread().interrupt();
                // 中断时增加退避级别
                escalateBackoff(entityType, entityId);
                for (String m : metrics) {
                    result.put(m, 0L);
                }
                return result;
            } finally {
                // 确保锁被释放
                if (locked) {
                    try {
                        lock.unlock();
                    } catch (Exception ignore) {
                    }
                }
            }
        } else {
            // SDS数据正常，直接从原始数据中读取各个指标的值
            for (String m : metrics) {
                Integer idx = CounterSchema.NAME_TO_IDX.get(m);
                if (idx == null) continue;
                // 计算在字节数组中的偏移量
                int off = idx * CounterSchema.FIELD_SIZE;
                // 从字节数组中读取32位大端整型值
                long val = readInt32BE(raw, off); // 大端读取单段 32 位值
                result.put(m, val);
            }
        }
        return result;
    }


    /**
     * 批量获取实体计数（管道批量 GET 降低 RTT）。
     * 缺失或结构异常（长度不符）时按零返回，保证接口稳定。
     *
     * @param entityType 实体类型
     * @param entityIds  实体ID列表
     * @param metrics    指标名列表
     * @return 每个实体的指标计数映射
     */
    @Override
    public Map<String, Map<String, Long>> getCountsBatch(String entityType, List<String> entityIds, List<String> metrics) {
        // 初始化返回结果映射，保持插入顺序
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        // 参数校验：任一参数为空或空列表时直接返回空结果
        if (entityIds == null || entityIds.isEmpty() || metrics == null || metrics.isEmpty()) {
            return out;
        }

        // 构建所有实体对应的SDS键列表
        List<String> keys = new ArrayList<>(entityIds.size());
        for (String eid : entityIds) {
            keys.add(CounterKeys.sdsKey(entityType, eid));
        }

        // 管道批量 GET：将多个 SDS 读取合并到一次往返
        // 通过Redis管道技术，将多个GET命令批量执行，提高性能
        List<Object> raws = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (String k : keys) {
                // 将所有GET命令添加到管道中，一次发送到Redis
                connection.stringCommands().get(k.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });

        // 计算预期的SDS数据长度：字段数量 × 每个字段字节数（4字节）
        int expectedLen = CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE;
        // 遍历每个实体ID，处理对应的SDS原始数据
        for (int i = 0; i < entityIds.size(); i++) {
            String eid = entityIds.get(i);
            // 获取对应位置的原始数据
            Object rawObj = i < raws.size() ? raws.get(i) : null;
            // 类型转换为字节数组
            byte[] raw = (rawObj instanceof byte[]) ? (byte[]) rawObj : null;

            // 为当前实体创建指标计数映射
            Map<String, Long> m = new LinkedHashMap<>();
            // 如果原始数据存在且长度符合预期，则解析数据
            if (raw != null && raw.length == expectedLen) {
                // 遍历所有指标，从SDS数据中提取对应的计数值
                for (String name : metrics) {
                    // 根据指标名获取对应的索引位置
                    Integer idx = CounterSchema.NAME_TO_IDX.get(name);
                    if (idx == null) continue;
                    // 计算在字节数组中的偏移量
                    int off = idx * CounterSchema.FIELD_SIZE;
                    // 从字节数组中读取32位大端整型值
                    long val = readInt32BE(raw, off);
                    m.put(name, val);
                }
            } else {
                // 当原始数据为空或长度异常时，为所有指标返回0
                // 这样可以避免接口失败与重建风暴
                for (String name : metrics) {
                    m.put(name, 0L); // 缺失或异常结构时补零，避免接口失败与重建风暴
                }
            }
            // 将当前实体的计数结果添加到总结果中
            out.put(eid, m);
        }
        return out;
    }


    /**
     * 是否点赞判定：基于分片位图在分片内做位测试。
     * 毫秒级读取，不依赖计数快照。
     */
    @Override
    public boolean isLiked(String entityType, String entityId, long userId) {
        long chunk = BitmapShard.chunkOf(userId);
        long bit = BitmapShard.bitOf(userId);
        return getBit(CounterKeys.bitmapKey("like", entityType, entityId, chunk), bit);
    }

    /**
     * 是否收藏判定：同点赞，基于分片位图位测试。
     */
    @Override
    public boolean isFaved(String entityType, String entityId, long userId) {
        long chunk = BitmapShard.chunkOf(userId);
        long bit = BitmapShard.bitOf(userId);
        return getBit(CounterKeys.bitmapKey("fav", entityType, entityId, chunk), bit);
    }

    /**
     * 读取位图某偏移位（GETBIT）。
     * @param key 位图分片键
     * @param offset 分片内位偏移
     * @return 位是否为 1
     */
    private boolean getBit(String key, long offset) {
        Boolean bit = redis.execute((RedisCallback<Boolean>) connection ->
                connection.stringCommands().getBit(key.getBytes(StandardCharsets.UTF_8), offset));
        return Boolean.TRUE.equals(bit);
    }

    /**
     * 读取 SDS 原始字节（固定结构，长度=字段数×4）。
     */
    private byte[] getRaw(String key) {
        return redis.execute((RedisCallback<byte[]>) connection ->
                connection.stringCommands().get(key.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 写入 SDS 原始字节（覆盖式写）。
     */
    private void setRaw(String key, byte[] val) {
        redis.execute((RedisCallback<Void>) connection -> {
            connection.stringCommands().set(key.getBytes(StandardCharsets.UTF_8), val);
            return null;
        });
    }

    /**
     * 是否处于指数退避期：期间跳过重建并返回降级结果。
     */
    private boolean inBackoff(String entityType, String entityId) {
        // 构建退避截止时间的Redis键
        String bKey = String.format("backoff:sds-rebuild:until:%s:%s", entityType, entityId);
        // 获取Redisson桶对象，存储退避截止时间戳
        RBucket<Long> bucket = redisson.getBucket(bKey);
        // 从Redis获取退避截止时间
        Long until = bucket.get();

        // 检查当前时间是否仍在退避期内（当前时间 < 退避截止时间）
        return until != null && System.currentTimeMillis() < until;
    }

    /**
     * 增加退避级别并设置下次允许尝试的时间（指数递增，封顶）。
     */
    private void escalateBackoff(String entityType, String entityId) {
        // 退避指数键，记录当前退避级别
        String eKey = String.format("backoff:sds-rebuild:exp:%s:%s", entityType, entityId);
        // 退避截止时间键，记录下次允许尝试的时间戳
        String uKey = String.format("backoff:sds-rebuild:until:%s:%s", entityType, entityId);

        // 获取退避指数桶
        RBucket<Integer> expB = redisson.getBucket(eKey);
        // 获取退避截止时间桶
        RBucket<Long> untilB = redisson.getBucket(uKey);
        // 获取当前退避指数
        Integer exp = expB.get();

        // 计算下一个退避指数，初始为0，每次递增1，最大不超过10
        int nextExp = Math.min(exp == null ? 0 : exp + 1, 10);
        // 计算退避延迟时间：base * 2^exp，但不超过最大退避时间
        long delay = Math.min(backoffBaseMs * (1L << nextExp), backoffMaxMs);
        // 计算下次允许尝试的时间戳
        long until = System.currentTimeMillis() + delay;

        // 设置新的退避指数到Redis
        expB.set(nextExp);
        // 设置退避截止时间，带过期时间避免长时间残留
        untilB.set(until, Duration.ofMillis(delay + 1000));
    }

    /**
     * 重置退避状态（成功重建后）。
     */
    private void resetBackoff(String entityType, String entityId) {
        // 退避指数键
        String eKey = String.format("backoff:sds-rebuild:exp:%s:%s", entityType, entityId);
        // 退避截止时间键
        String uKey = String.format("backoff:sds-rebuild:until:%s:%s", entityType, entityId);

        // 删除退避指数记录
        try {
            redisson.getBucket(eKey).delete();
        } catch (Exception ignore) {
        }

        // 删除退避截止时间记录
        try {
            redisson.getBucket(uKey).delete();
        } catch (Exception ignore) {
        }
    }

    /**
     * 限流判断：单位窗口可重建次数，防止抖动与风暴。
     */
    private boolean allowedByRateLimiter(String entityType, String entityId) {
        // 构建限流器的Redis键
        String rlKey = String.format("rl:sds-rebuild:%s:%s", entityType, entityId);
        // 获取Redisson限流器对象
        RRateLimiter limiter = redisson.getRateLimiter(rlKey);

        // 初始化限流器配置：固定速率类型，指定许可数量和时间窗口
        // RateType.OVERALL 表示总体速率限制
        // ratePermits 在 rateWindowSeconds 秒内允许的重建次数
        limiter.trySetRate(RateType.OVERALL, ratePermits, Duration.ofSeconds(rateWindowSeconds));
        // 再次设置（确保配置生效）

        // 尝试获取一个许可，如果当前超过限制则返回false
        return limiter.tryAcquire(1);
    }


    /**
     * 以大端序读取 32 位无符号整型。
     */
    private static long readInt32BE(byte[] buf, int off) {
        long n = 0;
        for (int i = 0; i < 4; i++) {
            n = (n << 8) | (buf[off + i] & 0xFFL);
        }
        return n;
    }

    /**
     * 以大端序写入 32 位无符号整型（截断到 0~2^32-1）。
     */
    private static void writeInt32BE(byte[] buf, int off, long val) {
        long n = Math.max(0, Math.min(val, 0xFFFF_FFFFL));
        buf[off] = (byte) ((n >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((n >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((n >>> 8) & 0xFF);
        buf[off + 3] = (byte) (n & 0xFF);
    }

    /**
     * 基于位图分片进行管道化 BITCOUNT 汇总，用于按事实重建计数。
     * 说明：当前使用 KEYS 枚举分片（生产建议维护索引集合），结果按分片 BITCOUNT 求和。
     */
    private long bitCountShardsPipelined(String metric, String etype, String eid) {
        String pattern = String.format("bm:%s:%s:%s:*", metric, etype, eid);
        // 生产环境建议以索引集合替代 KEYS
        Set<String> keys = redis.keys(pattern); 
        if (keys.isEmpty()) return 0L;

        // 管道批量 BITCOUNT 汇总
        List<Object> res = redis.executePipelined((RedisCallback<Object>) connection -> {
            for (String k : keys) {
                connection.stringCommands().bitCount(k.getBytes(StandardCharsets.UTF_8));
            }
            return null;
        });
        long sum = 0L;

        for (Object o : res) {
            if (o instanceof Number n) {
                sum += n.longValue();
            }
        }
        return sum;
    }

    // Redis 内嵌 Lua（Redis 5/6 的 Lua 5.1），位图原子切换（分片内偏移）
    private static final String TOGGLE_LUA = """
            local bmKey = KEYS[1]
            local offset = tonumber(ARGV[1])
            local op = ARGV[2] -- 'add' or 'remove'
            local prev = redis.call('GETBIT', bmKey, offset)
            if op == 'add' then
              if prev == 1 then return 0 end
              redis.call('SETBIT', bmKey, offset, 1)
              return 1
            elseif op == 'remove' then
              if prev == 0 then return 0 end
              redis.call('SETBIT', bmKey, offset, 0)
              return 1
            end
            return -1
            """;
}
