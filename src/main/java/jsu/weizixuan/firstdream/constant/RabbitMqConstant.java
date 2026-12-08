package jsu.weizixuan.firstdream.constant;

/**
 * @Title: RabbitMqConstant
 * @Author 魏子轩
 * @Package jsu.weizixuan.firstdream.constant
 * @Date 2026/1/10 15:09
 * @description: RabbitMq的字符信息
 */
public interface RabbitMqConstant {

    /**
     * 创建计数事件交
     */
    String COUNTER_EXCHANGE = "counter.exchange";
    String COUNTER_ROUTING_KEY = "counter.routingKey";
    String COUNTER_QUEUE = "counter.queue";

    /**
     * 创建计数重建事件
     */
    String COUNTER_REBUILD_ROUTING_KEY = "counter.rebuild.routingKey";
    String COUNTER_REBUILD_QUEUE = "counter.rebuild.queue";

    /**
     * 创建关系事件交换机
     */
    String OUTBOX_EXCHANGE = "outbox.exchange";
    String OUTBOX_ROUTING_KEY = "outbox.routingKey";
    String OUTBOX_QUEUE = "outbox.queue";

    /**
     * 创建搜索索引Outbox事件
     */
    String SEARCH_OUTBOX_ROUTING_KEY = "search.outbox.routingKey";
    String SEARCH_OUTBOX_QUEUE = "search.outbox.queue";
}
