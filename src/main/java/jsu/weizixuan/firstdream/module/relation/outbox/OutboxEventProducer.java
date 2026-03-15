package jsu.weizixuan.firstdream.module.relation.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jsu.weizixuan.firstdream.constant.RabbitMqConstant;
import jsu.weizixuan.firstdream.module.counter.event.CounterEvent;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

/**
 * Outbox事件生产者。
 * <p>职责：将Outbox表中的关系事件异步发送到RabbitMQ，供Canal消费者处理。</p>
 */
@Service
public class OutboxEventProducer {
    private final RabbitTemplate rabbitTemplate;

    /**
     * Outbox事件生产者构造函数。
     * @param rabbitTemplate RabbitMQ模板
     * @param objectMapper JSON序列化器（保留用于配置验证）
     */
    public OutboxEventProducer(RabbitTemplate rabbitTemplate, ObjectMapper objectMapper) {
        this.rabbitTemplate = rabbitTemplate;
    }

    /**
     * 发布Outbox事件到RabbitMQ。
     * @param payload 事件负载（JSON格式的关系事件）
     */
    public void publish(String payload) {
        try {
            rabbitTemplate.convertAndSend(RabbitMqConstant.OUTBOX_EXCHANGE,RabbitMqConstant.OUTBOX_ROUTING_KEY, payload);
        } catch (AmqpException e) {
            // 生产异常不抛出影响主流程；可接入告警
        }
    }
}