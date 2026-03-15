package jsu.weizixuan.firstdream.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Outbox 消息解析工具类。
 * <p>
 * 职责：从 Canal 消息中提取 outbox 表的变更数据，用于事件驱动架构的消息解析。
 * <p>
 * Canal 消息格式示例：
 * <pre>
 * {
 *   "table": "outbox",
 *   "type": "INSERT",
 *   "data": [
 *     {"id": 1, "aggregate_type": "USER", "aggregate_id": "123", "event_type": "USER_CREATED", "payload": "..."},
 *     {"id": 2, "aggregate_type": "USER", "aggregate_id": "456", "event_type": "USER_UPDATED", "payload": "..."}
 *   ]
 * }
 * </pre>
 * <p>
 * 使用场景：配合 {@link jsu.weizixuan.firstdream.module.relation.outbox.CanalOutboxConsumer}
 * 消费 RabbitMQ 中的 Canal 消息，解析出具体的领域事件数据。
 */
public final class OutboxMessageUtil {
    private OutboxMessageUtil() {}

    /**
     * 从 Canal 消息中提取 outbox 表的变更行数据。
     * <p>
     * 解析逻辑：
     * <ol>
     *   <li>校验消息格式：必须包含 table、type、data 字段</li>
     *   <li>校验表名：仅处理 outbox 表的变更</li>
     *   <li>校验操作类型：仅处理 INSERT 和 UPDATE 操作</li>
     *   <li>提取数据：返回 data 数组中的所有行</li>
     * </ol>
     * <p>
     * 异常处理：任何解析错误（JSON 格式错误、字段缺失、类型不匹配等）
     * 都会返回空列表，确保不会因单条消息错误影响消费者正常运行。
     *
     * @param objectMapper JSON 序列化器，用于解析消息
     * @param message Canal 消息的 JSON 字符串
     * @return outbox 表的变更行列表；如果消息格式不正确或非 outbox 表变更，返回空列表
     */
    public static List<JsonNode> extractRows(ObjectMapper objectMapper, String message) {
        try {
            // 解析 JSON 消息根节点
            JsonNode root = objectMapper.readTree(message);

            // 校验表名：只处理 outbox 表的消息
            JsonNode table = root.get("table");
            if (table == null || !"outbox".equals(table.asText())) {
                return Collections.emptyList();
            }

            // 校验操作类型：只处理 INSERT 和 UPDATE，忽略 DELETE
            JsonNode type = root.get("type");
            if (type == null || (!"INSERT".equals(type.asText()) && !"UPDATE".equals(type.asText()))) {
                return Collections.emptyList();
            }

            // 提取数据数组
            JsonNode data = root.get("data");
            if (data == null || !data.isArray()) {
                return Collections.emptyList();
            }

            // 将所有行添加到结果列表
            List<JsonNode> rows = new ArrayList<>();
            data.forEach(rows::add);
            return rows;
        } catch (Exception e) {
            // 异常场景：消息格式错误、JSON 解析失败等，返回空列表避免阻塞消费线程
            return Collections.emptyList();
        }
    }
}
