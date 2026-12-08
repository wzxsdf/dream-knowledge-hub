package jsu.weizixuan.firstdream.module.search.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;

import jsu.weizixuan.firstdream.constant.RabbitMqConstant;
import jsu.weizixuan.firstdream.module.search.index.SearchIndexService;
import jsu.weizixuan.firstdream.utils.OutboxMessageUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 搜索索引的 Outbox 消费者：监听 canal-outbox，驱动 ES 索引的增量更新。
 * 仅处理 entity=knowpost 的 upsert 与软删。
 */
@Service
@RequiredArgsConstructor
public class CanalOutboxConsumerSearch {
    private final ObjectMapper objectMapper;
    private final SearchIndexService indexService;

    /**
     * 消费 outbox 消息，解析合法行并按实体类型更新索引。
     */
    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(name = RabbitMqConstant.SEARCH_OUTBOX_QUEUE, durable = "true"),
            exchange = @Exchange(name = RabbitMqConstant.OUTBOX_EXCHANGE),
            key = {RabbitMqConstant.SEARCH_OUTBOX_ROUTING_KEY}
    ), containerFactory = "singleContainerFactory")
    public void onMessage(Message message, Channel channel) {
        try {
            // 校验消息体完整性,空消息直接确认并跳过处理
            if (message.getBody() == null) {
                channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
                return;
            }

            List<JsonNode> rows = OutboxMessageUtil.extractRows(objectMapper, new String(message.getBody()));

            if (rows.isEmpty()) {
                channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
                return;
            }

            for (JsonNode row : rows) {
                JsonNode payloadNode = row.get("payload");
                if (payloadNode == null) {
                    continue;
                }

                JsonNode payload = objectMapper.readTree(payloadNode.asText());
                String entity = text(payload.get("entity"));
                String op = text(payload.get("op"));
                Long id = asLong(payload.get("id"));
                if (!"knowpost".equals(entity) || id == null) {
                    continue;
                }

                // 软删与 upsert，均覆盖写入同一文档 ID，保证幂等
                if ("delete".equalsIgnoreCase(op)) {
                    indexService.softDeleteKnowPost(id);
                } else {
                    indexService.upsertKnowPost(id);
                }
            }
            // 提交位点，确保"已处理"的语义
            channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
        } catch (Exception ignored) {}
    }

    private String text(JsonNode n) {
        return n == null ? null : n.asText();
    }

    private Long asLong(JsonNode n) {
        if (n == null) {
            return null;
        }

        try {
            return Long.parseLong(n.asText());
        } catch (Exception e) {
            return null;
        }
    }
}
