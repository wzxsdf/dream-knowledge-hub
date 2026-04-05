package jsu.weizixuan.firstdream.module.counter.event;

import lombok.Data;

/**
 * 计数事件模型。
 *
 * <p>用于描述一次状态变化导致的计数增量（如点赞 +1 / 取消点赞 -1），
 * 由生产者发送到 Kafka，消费者聚合后折叠到汇总计数。</p>
 */
@Data
public class CounterEvent {
    /**
     * 实体类型，如knowpost、article、video等。
     * 用于区分不同业务域的计数实体。
     */
    private String entityType;

    /**
     * 实体ID，具体的业务实体标识。
     * 通常为数据库主键或分布式ID。
     */
    private String entityId;

    /**
     * 指标名称，如like（点赞）、fav（收藏）、comment（评论）等。
     * 对应CounterSchema中定义的指标。
     */
    private String metric;

    /**
     * Schema索引，指标在SDS固定结构中的位置。
     * 见CounterSchema.NAME_TO_IDX映射关系。
     */
    private int idx;

    /**
     * 触发该计数变化的用户ID。
     * 用于审计和用户行为分析。
     */
    private long userId;

    /**
     * 计数增量，+1表示增加（点赞），-1表示减少（取消点赞）。
     * 支持负数实现撤销操作。
     */
    private int delta;

    /**
     * 构造计数事件。
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param metric 指标名称
     * @param idx Schema索引
     * @param userId 用户ID
     * @param delta 增量值
     */
    public CounterEvent(String entityType, String entityId, String metric, int idx, long userId, int delta) {
        this.entityType = entityType;
        this.entityId = entityId;
        this.metric = metric;
        this.idx = idx;
        this.userId = userId;
        this.delta = delta;
    }

    /**
     * 静态工厂方法，创建计数事件实例。
     * 提供更语义化的创建方式。
     *
     * @param entityType 实体类型
     * @param entityId 实体ID
     * @param metric 指标名称
     * @param idx Schema索引
     * @param userId 用户ID
     * @param delta 增量值
     * @return CounterEvent实例
     */
    public static CounterEvent of(String entityType, String entityId, String metric, int idx, long userId, int delta) {
        return new CounterEvent(entityType, entityId, metric, idx, userId, delta);
    }
}