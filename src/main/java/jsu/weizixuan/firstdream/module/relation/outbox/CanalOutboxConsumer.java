package jsu.weizixuan.firstdream.module.relation.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.rabbitmq.client.Channel;
import jsu.weizixuan.firstdream.constant.RabbitMqConstant;
import jsu.weizixuan.firstdream.module.relation.event.RelationEvent;
import jsu.weizixuan.firstdream.module.relation.event.RelationEventProcessor;
import jsu.weizixuan.firstdream.utils.OutboxMessageUtil;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Canal Outbox 消费者。
 * 职责：消费 Canal 桥接写入的 outbox 主题消息，提取 payload 并反序列化为 RelationEvent，交由处理器落库与更新缓存/计数；使用手动位点确保处理成功语义。
 */
@Service
public class CanalOutboxConsumer {
    private final ObjectMapper objectMapper;
    private final RelationEventProcessor processor;

    /**
     * Outbox 消费者构造函数。
     * @param objectMapper JSON 序列化器
     * @param processor 关系事件处理器
     */
    public CanalOutboxConsumer(ObjectMapper objectMapper, RelationEventProcessor processor) {
        this.objectMapper = objectMapper;
        this.processor = processor;
    }

    /**
     * 消费 Canal outbox 消息并转为关系事件处理。
     * 监听 Canal→Kafka 桥接写入的 outbox 主题；使用手动位点提交
     */
    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(name = RabbitMqConstant.OUTBOX_QUEUE, durable = "true"),
            exchange = @Exchange(name = RabbitMqConstant.OUTBOX_EXCHANGE),
            key = {RabbitMqConstant.OUTBOX_ROUTING_KEY}
    ),containerFactory = "singleContainerFactory")
    public void onMessage(Message message, Channel channel) {
        try {
            // 校验消息体完整性,空消息直接确认并跳过处理
            if (message.getBody()==null){
                channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
                return;
            }

            // 从Canal消息中提取变更行数据(JSON格式)
            List<JsonNode> rows = OutboxMessageUtil.extractRows(objectMapper,new String(message.getBody()));

            // 无有效数据时直接确认消息,避免阻塞队列
            if (rows.isEmpty()) {
                channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
                return;
            }

            // 遍历所有变更行,逐条解析payload并处理关系事件
            for (JsonNode row : rows) {
                // 提取payload字段(包含实际的事件数据)
                JsonNode payloadNode = row.get("payload");
                if (payloadNode == null) {
                    continue;
                }

                // 反序列化JSON为RelationEvent对象
                RelationEvent evt = objectMapper.readValue(payloadNode.asText(), RelationEvent.class);

                // 委托给事件处理器执行业务逻辑(落库、缓存更新、计数维护)
                processor.process(evt);
            }

            // 所有事件处理成功后手动ACK确认,确保消息不丢失
            channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
        } catch (Exception ignored) {
            // 异常场景:消息处理失败,未被ACK的消息将由RabbitMQ重新投递(根据重试策略)
        }
    }
}

