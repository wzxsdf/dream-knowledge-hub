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
     * 点赞操作：位图原子置位，仅在未点赞状态时生效。
     *
     * <p>执行流程：</p>
     * <ol>
     *   <li>计算位图分片位置（chunk + bit）</li>
     *   <li>执行Lua脚本原子切换位图状态</li>
     *   <li>如果状态变化，发布计数增量事件（delta=+1）</li>
     *   <li>发布本地Spring事件供缓存失效等快速路径使用</li>
     * </ol>
     *
     * <p>幂等性保证：重复调用不会产生错误结果，返回false表示状态未变化</p>
     *
     * @param entityType 实体类型（如knowpost、article）
     * @param entityId 实体ID
     * @param userId 操作用户ID
     * @return true表示点赞成功（状态从未点赞变为已点赞），false表示已点赞（幂等）
     */
    @Override
    public boolean like(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "like", CounterSchema.IDX_LIKE, true);
    }

    /**
     * 取消点赞操作：位图原子清零，仅在已点赞状态时生效。
     *
     * <p>执行流程：</p>
     * <ol>
     *   <li>执行Lua脚本原子切换位图状态</li>
     *   <li>如果状态变化，发布计数增量事件（delta=-1）</li>
     *   <li>异步聚合消费者会将增量应用到SDS计数</li>
     * </ol>
     *
     * <p>幂等性保证：重复调用不会产生错误结果，返回false表示未点赞状态</p>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param userId 操作用户ID
     * @return true表示取消成功（状态从已点赞变为未点赞），false表示未点赞（幂等）
     */
    @Override
    public boolean unlike(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "like", CounterSchema.IDX_LIKE, false);
    }

    /**
     * 收藏操作：位图原子置位，仅在未收藏状态时生效。
     *
     * <p>与点赞操作类似的实现逻辑，使用不同的指标索引和位图键前缀</p>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param userId 操作用户ID
     * @return true表示收藏成功，false表示已收藏（幂等）
     */
    @Override
    public boolean fav(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "fav", CounterSchema.IDX_FAV, true);
    }

    /**
     * 取消收藏操作：位图原子清零，仅在已收藏状态时生效。
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param userId 操作用户ID
     * @return true表示取消成功，false表示未收藏（幂等）
     */
    @Override
    public boolean unfav(String entityType, String entityId, long userId) {
        return toggle(entityType, entityId, userId, "fav", CounterSchema.IDX_FAV, false);
    }

    /**
     * 位图状态切换核心方法：原子性地修改用户行为状态，并发布增量事件。
     *
     * <p>设计思想：</p>
     * <ul>
     *   <li>同步路径：位图状态切换（<5ms），保证事实记录的实时性和准确性</li>
     *   <li>异步路径：事件发布 → 聚合刷写 → SDS更新（<1s），最终一致性</li>
     * </ul>
     *
     * <p>执行流程：</p>
     * <ol>
     *   <li>根据用户ID计算分片位置（避免单键膨胀）</li>
     *   <li>执行Lua脚本原子切换位图状态</li>
     *   <li>仅在状态变化时（返回1）执行后续操作</li>
     *   <li>发布RabbitMQ事件供聚合消费者处理</li>
     *   <li>发布Spring本地事件供缓存失效等快速路径使用</li>
     * </ol>
     *
     * <p>分片策略：</p>
     * <ul>
     *   <li>chunk = userId / 32768：确定分片编号</li>
     *   <li>bit = userId % 32768：确定分片内偏移</li>
     *   <li>每分片32K位 = 4KB，平衡空间效率和操作复杂度</li>
     * </ul>
     *
     * @param etype 实体类型（如knowpost）
     * @param eid 实体ID
     * @param uid 用户ID
     * @param metric 指标名称（like/fav）
     * @param idx 指标在SDS中的索引位置
     * @param add true表示置位（点赞/收藏），false表示清零（取消）
     * @return true表示状态发生变化，false表示状态未变（幂等）
     */
    private boolean toggle(String etype, String eid, long uid, String metric, int idx, boolean add) {
        // 步骤1：计算位图分片位置
        // 按用户ID映射到具体分片，避免单键因用户ID偏移过大而膨胀
        long chunk = BitmapShard.chunkOf(uid);    // 分片编号
        long bit = BitmapShard.bitOf(uid);        // 分片内位偏移（0-32767）

        // 步骤2：构建位图键和Lua脚本参数
        String bmKey = CounterKeys.bitmapKey(metric, etype, eid, chunk);
        List<String> keys = List.of(bmKey);
        List<String> args = List.of(String.valueOf(bit), add ? "add" : "remove");

        // 步骤3：执行Lua脚本原子切换位图状态
        // 返回值：1=状态变化，0=状态未变（幂等），-1=参数错误
        Long changed = redis.execute(toggleScript, keys, args.toArray());
        boolean ok = changed == 1L;

        // 步骤4：仅在状态变化时发布事件
        if (ok) {
            // 计算增量：添加为+1，移除为-1
            int delta = add ? 1 : -1;

            // 发布RabbitMQ事件，由聚合消费者异步处理
            // 分区策略：按实体维度保证同一实体的事件顺序性
            eventProducer.publish(CounterEvent.of(etype, eid, metric, idx, uid, delta));

            // 发布Spring本地事件，触发缓存失效等快速路径
            eventPublisher.publishEvent(CounterEvent.of(etype, eid, metric, idx, uid, delta));
        }
        return ok;
    }

    /**
     * 获取实体计数汇总（SDS固定结构）。
     *
     * <p>读取策略：</p>
     * <ol>
     *   <li>优先从SDS读取（最快路径）</li>
     *   <li>SDS缺失或损坏时触发重建机制</li>
     *   <li>重建时从位图统计真实计数（保证正确性）</li>
     * </ol>
     *
     * <p>重建保护机制（防止热点实体重建风暴）：</p>
     * <ul>
     *   <li>限流器：10秒内最多3次重建请求</li>
     *   <li>指数退避：连续失败时退避时间指数增长（500ms → 30s）</li>
     *   <li>分布式锁：同时只有一个实例执行重建</li>
     * </ul>
     *
     * <p>降级策略：</p>
     * <ul>
     *   <li>限流触发：返回零值计数</li>
     *   <li>退避期间：返回零值计数</li>
     *   <li>获取锁失败：返回零值计数</li>
     * </ul>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param metrics 需要查询的指标列表
     * @return 指标到计数值的映射（正常时返回真实值，降级时返回零值）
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
     * 批量获取实体计数（高性能优化版本）。
     *
     * <p>性能优化策略：</p>
     * <ul>
     *   <li>使用Redis Pipeline技术：一次往返获取多个实体数据</li>
     *   <li>网络往返优化：从N次RTT降低到1次RTT</li>
     *   <li>批量操作：适合Feed流等需要大量计数展示的场景</li>
     * </ul>
     *
     * <p>容错策略：</p>
     * <ul>
     *   <li>SDS数据正常：解析并返回真实计数</li>
     *   <li>SDS数据缺失/异常：返回零值计数（不触发重建）</li>
     *   <li>接口稳定性优先：避免批量查询时因个别实体问题导致整体失败</li>
     * </ul>
     *
     * <p>性能对比：</p>
     * <ul>
     *   <li>循环单次查询：N个实体 = N次RTT</li>
     *   <li>批量查询：N个实体 = 1次RTT</li>
     *   <li>假设RTT=5ms，100个实体：500ms → 5ms</li>
     * </ul>
     *
     * @param entityType 实体类型（如knowpost）
     * @param entityIds 实体ID列表（批量查询）
     * @param metrics 指标名列表（如["like", "fav"]）
     * @return 每个实体的指标计数映射，格式：{entityId: {metric: count}}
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
     * 判断用户是否已点赞指定实体。
     *
     * <p>技术实现：</p>
     * <ul>
     *   <li>基于位图分片快速查询（O(1)复杂度）</li>
     *   <li>直接读取位图事实层，不依赖SDS计数</li>
     *   <li>性能：毫秒级响应，适合高频调用</li>
     * </ul>
     *
     * <p>使用场景：</p>
     * <ul>
     *   <li>前端UI状态展示（点赞按钮高亮）</li>
     *   <li>业务逻辑判断（检查重复点赞）</li>
     *   <li>权限控制（仅作者可操作等）</li>
     * </ul>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param userId 用户ID
     * @return true表示已点赞，false表示未点赞
     */
    @Override
    public boolean isLiked(String entityType, String entityId, long userId) {
        long chunk = BitmapShard.chunkOf(userId);
        long bit = BitmapShard.bitOf(userId);
        return getBit(CounterKeys.bitmapKey("like", entityType, entityId, chunk), bit);
    }

    /**
     * 判断用户是否已收藏指定实体。
     *
     * <p>实现原理同isLiked，使用收藏位图分片查询</p>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param userId 用户ID
     * @return true表示已收藏，false表示未收藏
     */
    @Override
    public boolean isFaved(String entityType, String entityId, long userId) {
        long chunk = BitmapShard.chunkOf(userId);
        long bit = BitmapShard.bitOf(userId);
        return getBit(CounterKeys.bitmapKey("fav", entityType, entityId, chunk), bit);
    }

    /**
     * 读取位图中指定偏移位的值（GETBIT命令的封装）。
     *
     * <p>技术细节：</p>
     * <ul>
     *   <li>使用Redis GETBIT命令读取单bit值</li>
     *   <li>返回值：0或1，分别表示false和true</li>
     *   <li>类型安全：处理null值，统一返回Boolean</li>
     * </ul>
     *
     * @param key 位图分片键
     * @param offset 分片内位偏移（0-32767）
     * @return true表示位为1，false表示位为0或键不存在
     */
    private boolean getBit(String key, long offset) {
        Boolean bit = redis.execute((RedisCallback<Boolean>) connection ->
                connection.stringCommands().getBit(key.getBytes(StandardCharsets.UTF_8), offset));
        return Boolean.TRUE.equals(bit);
    }

    /**
     * 读取SDS原始字节数据。
     *
     * <p>SDS（Structured Data Storage）采用固定长度的二进制结构：</p>
     * <ul>
     *   <li>长度 = schema_len × field_size = 5 × 4 = 20字节</li>
     *   <li>格式：大端序32位整数数组</li>
     *   <li>优势：紧凑高效，一次GET获取所有指标</li>
     * </ul>
     *
     * @param key SDS的Redis键
     * @return SDS原始字节数据，不存在时返回null
     */
    private byte[] getRaw(String key) {
        return redis.execute((RedisCallback<byte[]>) connection ->
                connection.stringCommands().get(key.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 写入SDS原始字节数据（覆盖式写入）。
     *
     * <p>使用场景：</p>
     * <ul>
     *   <li>重建计数：从位图统计后写回SDS</li>
     *   <li>初始化：创建新实体的计数结构</li>
     *   <li>修复：纠正损坏的SDS数据</li>
     * </ul>
     *
     * @param key SDS的Redis键
     * @param val SDS字节数据（必须为20字节）
     */
    private void setRaw(String key, byte[] val) {
        redis.execute((RedisCallback<Void>) connection -> {
            connection.stringCommands().set(key.getBytes(StandardCharsets.UTF_8), val);
            return null;
        });
    }

    /**
     * 检查实体是否处于指数退避期。
     *
     * <p>退避机制目的：</p>
     * <ul>
     *   <li>防止热点实体频繁重建导致性能问题</li>
     *   <li>避免重建失败后的无限重试</li>
     *   <li>保护系统稳定性</li>
     * </ul>
     *
     * <p>退避策略：</p>
     * <ul>
     *   <li>初始：500ms</li>
     *   <li>指数增长：500ms → 1s → 2s → 4s → ... → 30s（封顶）</li>
     *   <li>退避期间：返回零值计数，不触发重建</li>
     *   <li>成功后：重置退避状态</li>
     * </ul>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @return true表示处于退避期，false表示可以尝试重建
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
     * 增加退避级别并设置下次允许尝试的时间（指数递增）。
     *
     * <p>执行流程：</p>
     * <ol>
     *   <li>读取当前退避指数（默认0）</li>
     *   <li>指数+1，最大不超过10</li>
     *   <li>计算退避延迟：base × 2^exp，最大30秒</li>
     *   <li>设置退避截止时间戳到Redis</li>
     * </ol>
     *
     * <p>退避时间表：</p>
     * <ul>
     *   <li>第1次：500ms</li>
     *   <li>第2次：1s</li>
     *   <li>第3次：2s</li>
     *   <li>第4次：4s</li>
     *   <li>第5次：8s</li>
     *   <li>第6次：16s</li>
     *   <li>第7+次：30s（封顶）</li>
     * </ul>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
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
     * 重置退避状态（重建成功后调用）。
     *
     * <p>清理操作：</p>
     * <ul>
     *   <li>删除退避指数记录</li>
     *   <li>删除退避截止时间记录</li>
     *   <li>下次重建将从初始状态开始（无退避）</li>
     * </ul>
     *
     * <p>调用时机：</p>
     * <ul>
     *   <li>SDS重建成功后</li>
     *   <li>计数恢复正常后</li>
     * </ul>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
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
     * 限流判断：控制单位时间窗口内的重建次数，防止重建风暴。
     *
     * <p>限流策略：</p>
     * <ul>
     *   <li>使用Redisson的RRateLimiter实现</li>
     *   <li>默认配置：10秒内最多3次重建</li>
     *   <li>超出限制：返回false，触发退避</li>
     * </ul>
     *
     * <p>保护目的：</p>
     * <ul>
     *   <li>防止热点实体（如热门贴文）频繁重建</li>
     *   <li>避免重建风暴影响系统性能</li>
     *   <li>优先保证正常查询性能</li>
     * </ul>
     *
     * <p>配置参数：</p>
     * <ul>
     *   <li>counter.rebuild.rate.permits：窗口许可数（默认3）</li>
     *   <li>counter.rebuild.rate.window-seconds：窗口时长（默认10秒）</li>
     * </ul>
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @return true表示允许重建，false表示超出限流阈值
     */
    private boolean allowedByRateLimiter(String entityType, String entityId) {
        // 构建限流器的Redis键
        String rlKey = String.format("rl:sds-rebuild:%s:%s", entityType, entityId);
        // 获取Redisson限流器对象
        RRateLimiter limiter = redisson.getRateLimiter(rlKey);

        // 初始化限流器配置：固定速率类型，指定许可数量和时间窗口
        // RateType.OVERALL 表示总体速率限制
        // ratePermits 在 rateWindowSeconds 秒内允许的重建次数
        limiter.trySetRate(RateType.OVERALL, ratePermits, rateWindowSeconds, RateIntervalUnit.SECONDS);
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
     * 基于位图分片进行管道化BITCOUNT汇总，用于按事实重建计数。
     *
     * <p>使用场景：</p>
     * <ul>
     *   <li>SDS数据缺失时的按需重建</li>
     *   <li>数据校验和修复</li>
     *   <li>从位图事实层恢复真实计数</li>
     * </ul>
     *
     * <p>性能优化：</p>
     * <ul>
     *   <li>使用Redis Pipeline批量BITCOUNT</li>
     *   <li>一次往返统计所有分片</li>
     *   <li>相比循环单次查询，性能提升N倍</li>
     * </ul>
     *
     * <p>实现细节：</p>
     * <ol>
     *   <li>使用KEYS命令匹配所有位图分片键</li>
     *   <li>构建Pipeline批量执行BITCOUNT</li>
     *   <li>累加所有分片的位统计结果</li>
     * </ol>
     *
     * <p>生产环境优化建议：</p>
     * <ul>
     *   <li>使用索引集合替代KEYS命令（避免阻塞）</li>
     *   <li>维护分片索引列表（如Set存储）</li>
     *   <li>定时清理无效分片</li>
     * </ul>
     *
     * @param metric 指标名称（如like、fav）
     * @param etype 实体类型
     * @param eid 实体ID
     * @return 所有分片的位统计总和（真实计数）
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

    // Redis 内嵌 Lua 脚本：位图原子切换（支持分片内偏移）
    // 功能：在位图中原子性地添加或删除某个偏移位的标记
    // 用途：实现"是否点赞/收藏"的幂等性切换，避免并发冲突
    private static final String TOGGLE_LUA = """
            -- 参数声明
            local bmKey = KEYS[1]           -- 位图键（如：bm:like:knowpost:123）
            local offset = tonumber(ARGV[1]) -- 位图偏移量（用户ID在分片内的偏移）
            local op = ARGV[2]              -- 操作类型：'add'（添加）或 'remove'（移除）

            -- 读取当前位的值（0 或 1）
            local prev = redis.call('GETBIT', bmKey, offset)

            -- 添加操作：将指定位设置为 1
            if op == 'add' then
              if prev == 1 then return 0 end  -- 已经是 1，幂等返回 0（未变更）
              redis.call('SETBIT', bmKey, offset, 1)  -- 设置为 1
              return 1  -- 返回 1 表示成功添加（状态发生变更）
            -- 移除操作：将指定位设置为 0
            elseif op == 'remove' then
              if prev == 0 then return 0 end  -- 已经是 0，幂等返回 0（未变更）
              redis.call('SETBIT', bmKey, offset, 0)  -- 设置为 0
              return 1  -- 返回 1 表示成功移除（状态发生变更）
            end

            -- 异常情况：操作类型不合法
            return -1
            """;
}
