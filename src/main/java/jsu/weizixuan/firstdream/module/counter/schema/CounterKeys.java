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
    public static String sdsKey(String entityType, String entityId) {
        return String.format("cnt:%s:%s:%s", CounterSchema.SCHEMA_ID, entityType, entityId); // 固定结构计数（SDS）键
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
    public static String bitmapKey(String metric, String entityType, String entityId, long chunk) {
        return String.format("bm:%s:%s:%s:%d", metric, entityType, entityId, chunk); // 位图事实层（分片）
    }

     /**
     * 聚合增量持久化桶（Hash）：agg:{schema}:{etype}:{eid}
     * @param entityType 聚合实体类型
     * @param entityId 聚合实体 ID
     * @return 聚合增量持久化桶
     */
    public static String aggKey(String entityType, String entityId) {
        return String.format("agg:%s:%s:%s", CounterSchema.SCHEMA_ID, entityType, entityId); // 刷写前的增量存储桶
    }
}