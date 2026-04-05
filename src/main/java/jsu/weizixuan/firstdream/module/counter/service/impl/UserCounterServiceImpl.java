package jsu.weizixuan.firstdream.module.counter.service.impl;


import jsu.weizixuan.firstdream.module.counter.schema.UserCounterKeys;
import jsu.weizixuan.firstdream.module.counter.service.CounterService;
import jsu.weizixuan.firstdream.module.counter.service.UserCounterService;
import jsu.weizixuan.firstdream.module.knowpost.mapper.KnowPostMapper;
import jsu.weizixuan.firstdream.module.relation.mapper.RelationMapper;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 用户维度计数服务实现。
 *
 * <p>职责：</p>
 * - 异步维护关注/粉丝/发文/获赞/获收藏计数（SDS）；
 * - 提供按需重建能力以纠偏异常；
 * - 重建过程聚合作者所有内容的获赞/获收藏总数。
 */
@Service
public class UserCounterServiceImpl implements UserCounterService {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> incrScript;
    private final KnowPostMapper knowPostMapper;
    private final CounterService counterService;
    private final RelationMapper relationMapper;

    public UserCounterServiceImpl(StringRedisTemplate redis,
                                  KnowPostMapper knowPostMapper,
                                  CounterService counterService,
                                  RelationMapper relationMapper) {
        this.redis = redis;
        this.knowPostMapper = knowPostMapper;
        this.counterService = counterService;
        this.relationMapper = relationMapper;
        this.incrScript = new DefaultRedisScript<>();
        this.incrScript.setResultType(Long.class);
        // 用户维度计数原子折叠（1 基坐标）
        this.incrScript.setScriptText(INCR_FIELD_LUA);
    }

    /**
     * 增量更新用户关注数。
     *
     * <p>调用时机：</p>
     * <ul>
     *   <li>用户关注其他用户时（delta=+1）</li>
     *   <li>用户取消关注时（delta=-1）</li>
     * </ul>
     *
     * <p>实现方式：</p>
     * <ul>
     *   <li>使用Lua脚本原子性更新SDS</li>
     *   <li>存储位置：SDS第1个字段（索引1）</li>
     *   <li>支持负数增量，下限为0</li>
     * </ul>
     *
     * @param userId 用户ID
     * @param delta 增量值（+1/-1）
     */
    @Override
    public void incrementFollowings(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        // 参数：key, schemaLen(5), fieldSize(4), idx(1), delta
        redis.execute(incrScript, List.of(key), "5", "4", "1", String.valueOf(delta));
    }

    /**
     * 增量更新用户粉丝数。
     *
     * <p>调用时机：</p>
     * <ul>
     *   <li>其他用户关注该用户时（delta=+1）</li>
     *   <li>其他用户取消关注时（delta=-1）</li>
     * </ul>
     *
     * @param userId 用户ID
     * @param delta 增量值（+1/-1）
     */
    @Override
    public void incrementFollowers(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        // 存储位置：SDS第2个字段（索引2）
        redis.execute(incrScript, List.of(key), "5", "4", "2", String.valueOf(delta));
    }

    /**
     * 增量更新用户发文数。
     *
     * <p>调用时机：</p>
     * <ul>
     *   <li>用户发布新内容时（delta=+1）</li>
     *   <li>用户删除内容时（delta=-1）</li>
     * </ul>
     *
     * @param userId 用户ID
     * @param delta 增量值（+1/-1）
     */
    @Override
    public void incrementPosts(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        // 存储位置：SDS第3个字段（索引3）
        redis.execute(incrScript, List.of(key), "5", "4", "3", String.valueOf(delta));
    }

    /**
     * 增量更新用户获赞数（作者维度）。
     *
     * <p>调用时机：</p>
     * <ul>
     *   <li>用户发布的内容被点赞时（delta=+1）</li>
     *   <li>用户发布的内容被取消点赞时（delta=-1）</li>
     * </ul>
     *
     * <p>统计维度：</p>
     * <ul>
     *   <li>聚合作者所有内容的获赞总数</li>
     *   <li>不包括用户自己的点赞行为</li>
     * </ul>
     *
     * @param userId 用户ID
     * @param delta 增量值（+1/-1）
     */
    @Override
    public void incrementLikesReceived(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        // 存储位置：SDS第4个字段（索引4）
        redis.execute(incrScript, List.of(key), "5", "4", "4", String.valueOf(delta));
    }

    /**
     * 增量更新用户获收藏数（作者维度）。
     *
     * <p>调用时机：</p>
     * <ul>
     *   <li>用户发布的内容被收藏时（delta=+1）</li>
     *   <li>用户发布的内容被取消收藏时（delta=-1）</li>
     * </ul>
     *
     * @param userId 用户ID
     * @param delta 增量值（+1/-1）
     */
    @Override
    public void incrementFavsReceived(long userId, int delta) {
        String key = UserCounterKeys.sdsKey(userId);
        // 存储位置：SDS第5个字段（索引5）
        redis.execute(incrScript, List.of(key), "5", "4", "5", String.valueOf(delta));
    }

    /**
     * 基于事实重建用户维度的所有计数。
     *
     * <p>使用场景：</p>
     * <ul>
     *   <li>用户计数数据异常时的修复</li>
     *   <li>数据迁移后的重建</li>
     *   <li>定期数据校验和纠偏</li>
     * </ul>
     *
     * <p>重建策略：</p>
     * <ol>
     *   <li>从数据库查询真实的关注数和粉丝数</li>
     *   <li>获取用户发布的所有内容ID列表</li>
     *   <li>聚合作者全部内容的获赞和获收藏总数</li>
     *   <li>计算发文数（内容ID列表长度）</li>
     *   <li>一次性写入SDS，覆盖旧数据</li>
     * </ol>
     *
     * <p>数据来源：</p>
     * <ul>
     *   <li>关注数/粉丝数：从Relation模块查询（基于数据库）</li>
     *   <li>发文数：从KnowPost模块查询（基于数据库）</li>
     *   <li>获赞数/获收藏数：从Counter模块的SDS查询</li>
     * </ul>
     *
     * <p>注意事项：</p>
     * <ul>
     *   <li>耗时操作：对于发文数多的用户需要较长处理时间</li>
     *   <li>建议异步执行：避免阻塞主流程</li>
     *   <li>幂等性：可重复执行</li>
     * </ul>
     *
     * @param userId 用户ID
     */
    @Override
    public void rebuildAllCounters(long userId) {
        // 构建用户计数SDS的Redis键
        String key = UserCounterKeys.sdsKey(userId);
        // 从Redis获取当前的用户计数数据
        byte[] raw = redis.execute((RedisCallback<byte[]>) c -> c.stringCommands().get(key.getBytes(StandardCharsets.UTF_8)));
        // 计算SDS数据长度：5个字段 × 4字节/字段
        int len = 5 * 4;
        // 创建新的计数缓冲区
        byte[] buf = new byte[len];
        // 如果现有数据存在且长度正确，则保留现有值（避免覆盖其他字段）
        if (raw != null && raw.length == len) {
            // 保留已存在的值，按需覆盖
            System.arraycopy(raw, 0, buf, 0, len);
        }
        // 从数据库读取 关注数、粉丝数
        long followings = relationMapper.countFollowingActive(userId);
        long followers = relationMapper.countFollowerActive(userId);

        long posts;
        // 获取用户发布的所有内容ID列表
        List<Long> ids = knowPostMapper.listMyPublishedIds(userId);
        if (ids != null && !ids.isEmpty()) {
            // 计算发文数量
            posts = ids.size();
            long likeSum = 0L;  // 累计获赞总数
            long favSum = 0L;   // 累计获收藏总数
            for (Long id : ids) { // 聚合作者全部知文的获赞/获收藏总数
                // 获取单个内容的点赞和收藏计数
                Map<String, Long> v = counterService.getCounts("knowpost", String.valueOf(id), List.of("like", "fav"));
                likeSum += v.getOrDefault("like", 0L);
                favSum += v.getOrDefault("fav", 0L);
            }
            // 将计算结果写入SDS缓冲区的对应位置
            write32be(buf, 2 * 4, posts);    // 发文数写入第3个字段（索引2）
            write32be(buf, 3 * 4, likeSum);  // 获赞总数写入第4个字段（索引3）
            write32be(buf, 4 * 4, favSum);   // 获收藏总数写入第5个字段（索引4）
        } else {
            // 如果用户没有发布内容，则将相关计数设为0
            write32be(buf, 2 * 4, 0L);
            write32be(buf, 3 * 4, 0L);
            write32be(buf, 4 * 4, 0L);
        }
        // 将关注数和粉丝数写入SDS缓冲区的前两个字段
        write32be(buf, 0, followings);  // 关注数写入第1个字段（索引0）
        write32be(buf, 4, followers);   // 粉丝数写入第2个字段（索引1）

        // 将重建完成的计数数据回写到Redis SDS中
        redis.execute((RedisCallback<Void>) c -> {
            c.stringCommands().set(key.getBytes(StandardCharsets.UTF_8), buf);
            return null;
        });
    }


    private static final String INCR_FIELD_LUA = """
            -- 用户维度计数原子折叠（1 基坐标）
            local cntKey = KEYS[1]           -- 用户计数SDS的Redis键
            local schemaLen = tonumber(ARGV[1]) -- SDS模式长度（字段数）= 5
            local fieldSize = tonumber(ARGV[2]) -- 每个字段字节数 = 4
            local idx = tonumber(ARGV[3])        -- 要更新的字段索引（1-5）
            local delta = tonumber(ARGV[4])      -- 增量值（可正可负）
            
            -- 从大端序字节数组中读取32位整型值
            local function read32be(s, off)
              -- 从字符串s的off+1到off+4位置获取4个字节
              local b = {string.byte(s, off+1, off+4)}
              local n = 0
              -- 按大端序转换：高位字节在前，低位字节在后
              for i=1,4 do n = n * 256 + b[i] end
              return n
            end
            
            -- 将数值转换为大端序字节数组
            local function write32be(n)
              local t = {}
              -- 将数值转换为4个字节，按大端序排列
              for i=4,1,-1 do
                t[i] = n % 256    -- 取最低8位
                n = math.floor(n/256) -- 右移8位
              end
              return string.char(unpack(t))  -- 将字节数组转换为字符串
            end
            
            -- 获取当前计数值，如果不存在则创建默认全零数组
            local cnt = redis.call('GET', cntKey)
            if not cnt then
              -- 初始化为全零字符串（schemaLen * fieldSize 字节）
              cnt = string.rep(string.char(0), schemaLen * fieldSize)
            end
            
            -- 计算目标字段在字符串中的偏移位置
            local off = (idx - 1) * fieldSize
            -- 读取当前值并加上增量
            local v = read32be(cnt, off) + delta
            -- 边界检查：确保计数不小于0
            if v < 0 then v = 0 end
            -- 将新值转换为字节字符串
            local seg = write32be(v)
            -- 重新组装计数字符串：前半部分 + 新字段值 + 后半部分
            cnt = string.sub(cnt, 1, off) .. seg .. string.sub(cnt, off+fieldSize+1)
            -- 将更新后的计数写回Redis
            redis.call('SET', cntKey, cnt)
            -- 返回成功标识
            return 1
            """;

    private static long read32be(byte[] buf, int off) {
        if (buf == null || buf.length < off + 4) return 0L;
        long n = 0L;
        for (int i = 0; i < 4; i++) n = (n << 8) | (buf[off + i] & 0xFFL);
        return n;
    }

    private static void write32be(byte[] buf, int off, long val) {
        long n = Math.max(0, Math.min(val, 0xFFFF_FFFFL));
        buf[off] = (byte) ((n >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((n >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((n >>> 8) & 0xFF);
        buf[off + 3] = (byte) (n & 0xFF);
    }
}

