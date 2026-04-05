package jsu.weizixuan.firstdream.module.counter.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jsu.weizixuan.firstdream.constant.RabbitMqConstant;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

/**
 * 计数事件生产者。
 *
 * <p>职责：将业务产生的计数增量事件异步发送到 Kafka 主题，供聚合消费者处理。</p>
 */
@Service
public class CounterEventProducer {
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;

    public CounterEventProducer(RabbitTemplate rabbitTemplate, ObjectMapper objectMapper) {
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * 发布计数事件到消息队列（RabbitMQ）。
     *
     * <p>将计数增量事件异步发送到RabbitMQ交换机，供聚合消费者处理。
     * 采用异步解耦架构，确保主流程性能不受影响。</p>
     *
     * <p>异常处理策略：</p>
     * <ul>
     *   <li>序列化失败：不抛出异常，避免影响主流程</li>
     *   <li>发送失败：不抛出异常，建议接入监控告警</li>
     * </ul>
     *
     * @param event 计数事件，包含实体类型、ID、指标、增量等信息
     */
    public void publish(CounterEvent event) {
        try {
            // 将事件对象序列化为JSON字符串
            String payload = objectMapper.writeValueAsString(event);
            // 发送到RabbitMQ交换机，通过路由键分发到对应队列
            rabbitTemplate.convertAndSend(
                RabbitMqConstant.COUNTER_EXCHANGE,
                RabbitMqConstant.COUNTER_ROUTING_KEY,
                payload
            );
        } catch (JsonProcessingException e) {
            // 生产异常不抛出影响主流程，生产环境建议接入告警系统
            // 记录日志或发送告警通知运维人员
        }
    }
}