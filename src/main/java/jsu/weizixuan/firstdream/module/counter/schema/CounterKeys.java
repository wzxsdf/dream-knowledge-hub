package jsu.weizixuan.firstdream.module.counter.schema;

/**
 * Redis Key 生成工具。
 */
public final class CounterKeys {
    private CounterKeys() {}

    /**
     * 固定结构计数键：cnt:{schema}:{etype}:{eid}
     * 计数类数据
     * - 笔记维度的：阅读数、点赞数、收藏数、评论数、转发数
     * - 用户维度的：关注数、粉丝数、发布作品数、获得点赞数、获得收藏数
     * @param entityType 实体类型
     * @param entityId 实体 ID
     * @return 固定结构计数键
     */
    /**
     * 生成固定结构计数（SDS）的Redis键。
     * SDS采用固定长度的二进制结构存储多个指标，紧凑高效。
     *
     * 键格式：cnt:{schema}:{etype}:{eid}
     * 示例：cnt:v1:knowpost:12345
     *
     * @param entityType 实体类型（如knowpost、article等）
     * @param entityId 实体ID
     * @return SDS计数键
     */
    public static String sdsKey(String entityType, String entityId) {
        return String.format("cnt:%s:%s:%s", CounterSchema.SCHEMA_ID, entityType, entityId);
    }

    /**
     *  位图键：bm:{metric}:{etype}:{eid}:{chunk}
     *  位图专门记录每个用户的真实行为事实
     * @param metric 行为指标（like、fav 等）
     * @param entityType 实体类型（article、video 等）
     * @param entityId 实体 ID
     * @param chunk 分片编号
     * @return 位图键
     */
    /**
     * 生成位图分片的Redis键。
     * 位图用于记录每个用户的真实行为事实（如是否点赞），支持快速状态查询。
     *
     * 键格式：bm:{metric}:{etype}:{eid}:{chunk}
     * 示例：bm:like:knowpost:12345:0 （第0个分片，用户0-32767）
     *
     * @param metric 行为指标（如like、fav、comment等）
     * @param entityType 实体类型（如knowpost、article等）
     * @param entityId 实体ID
     * @param chunk 分片编号
     * @return 位图分片键
     */
    public static String bitmapKey(String metric, String entityType, String entityId, long chunk) {
        return String.format("bm:%s:%s:%s:%d", metric, entityType, entityId, chunk);
    }

     /**
     * 聚合增量持久化桶（Hash）：agg:{schema}:{etype}:{eid}
     * @param entityType 聚合实体类型
     * @param entityId 聚合实体 ID
     * @return 聚合增量持久化桶
     */
    /**
     * 生成聚合增量持久化桶的Redis键。
     * 使用Hash结构暂存计数增量，定时批量刷写到SDS，减少Redis操作次数。
     *
     * 键格式：agg:{schema}:{etype}:{eid}
     * Hash字段：idx（指标索引）
     * Hash值：delta（增量值）
     *
     * 示例：
     *   Key: agg:v1:knowpost:12345
     *   Field: 1 → Value: +15 (点赞增量)
     *   Field: 2 → Value: +8  (收藏增量)
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @return 聚合增量桶键
     */
    public static String aggKey(String entityType, String entityId) {
        return String.format("agg:%s:%s:%s", CounterSchema.SCHEMA_ID, entityType, entityId);
    }
}