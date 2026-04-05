package jsu.weizixuan.firstdream.module.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import jsu.weizixuan.firstdream.constant.RabbitMqConstant;
import jsu.weizixuan.firstdream.module.counter.schema.CounterKeys;
import jsu.weizixuan.firstdream.module.counter.schema.CounterSchema;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 计数事件聚合与刷写消费者。
 *
 * <p>职责：</p>
 * - 消费点赞/收藏等增量事件，写入 Redis 聚合桶（Hash）；
 * - 以固定延迟定时任务将聚合增量折叠到 SDS 固定结构计数；
 * - 刷写成功后删除聚合字段，避免重复加算。
 */
@Service
@Slf4j
public class CounterAggregationConsumer {

    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> incrScript;

    // 使用 Redis Hash 作为持久化聚合桶：agg:{schema}:{etype}:{eid} ，field=idx ，value=delta
    public CounterAggregationConsumer(ObjectMapper objectMapper, StringRedisTemplate redis) {
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.incrScript = new DefaultRedisScript<>();
        this.incrScript.setResultType(Long.class);
        this.incrScript.setScriptText(INCR_FIELD_LUA); // 原子将增量折叠到 SDS 指定段（大端 32 位）
    }

    /**
     * 消费计数事件并写入聚合桶（Hash结构）。
     *
     * <p>职责：</p>
     * <ul>
     *   <li>从RabbitMQ队列消费计数增量事件</li>
     *   <li>将增量持久化到Redis Hash聚合桶</li>
     *   <li>确认消息ACK（仅在持久化成功后）</li>
     * </ul>
     *
     * <p>聚合桶结构：</p>
     * <ul>
     *   <li>Key: agg:{schema}:{etype}:{eid}</li>
     *   <li>Field: idx（指标索引）</li>
     *   <li>Value: delta（累计增量值）</li>
     * </ul>
     *
     * <p>可靠性保证：</p>
     * <ul>
     *   <li>手动ACK机制：确保增量持久化成功后才确认</li>
     *   <li>失败重试：异常时不提交ACK，消息重新入队</li>
     *   <li>数据不丢：即使消费者宕机，未ACK消息会重新消费</li>
     * </ul>
     *
     * <p>配置说明：</p>
     * <ul>
     *   <li>单线程消费：确保同一实体的事件顺序性</li>
     *   <li>持久化队列：RabbitMQ重启后消息不丢失</li>
     * </ul>
     *
     * @param message RabbitMQ消息（包含CounterEvent的JSON序列化数据）
     * @param channel RabbitMQ通道（用于手动ACK）
     * @throws Exception 反序列化失败等异常
     */
    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(name = RabbitMqConstant.COUNTER_QUEUE, durable = "true"),
            exchange = @Exchange(name = RabbitMqConstant.COUNTER_EXCHANGE),
            key = {RabbitMqConstant.COUNTER_ROUTING_KEY}
    ),containerFactory = "singleContainerFactory")
    public void onMessage(Message message, Channel channel) throws Exception {
        CounterEvent evt = objectMapper.readValue(new String(message.getBody()), CounterEvent.class);
        if (evt == null) {
            log.error("消息内容缺失：{}", message);
            try {
                channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
            } catch (Exception e) {
                // 消息内容缺失，不进行重试
            }
            return;
        }
        String aggKey = CounterKeys.aggKey(evt.getEntityType(), evt.getEntityId());
        String field = String.valueOf(evt.getIdx());
        try {
            // 将增量持久化到 Redis Hash
            redis.opsForHash().increment(aggKey, field, evt.getDelta());
            // 成功后提交位点，绑定“已持久化”语义
            channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
        } catch (Exception ex) {
            // 不提交位点以便重试
        }
    }

    /**
     * 将聚合增量刷写到SDS固定结构计数（定时任务）。
     *
     * <p>执行频率：固定延迟1秒</p>
     * <p>一致性保证：秒级最终一致性</p>
     *
     * <p>执行流程：</p>
     * <ol>
     *   <li>扫描所有聚合桶键（模式：agg:v1:*）</li>
     *   <li>遍历每个聚合桶的Hash字段</li>
     *   <li>执行Lua脚本原子性折叠增量到SDS</li>
     *   <li>删除已刷写的聚合字段（避免重复加算）</li>
     *   <li>删除空的聚合桶键（降低键空间噪音）</li>
     * </ol>
     *
     * <p>技术细节：</p>
     * <ul>
     *   <li>Lua脚本保证原子性：读取-计算-写入一气呵成</li>
     *   <li>大端序32位操作：支持负数增量，下限为0</li>
     *   <li>幂等性：成功后删除字段，失败时保留字段供重试</li>
     * </ul>
     *
     * <p>生产环境优化建议：</p>
     * <ul>
     *   <li>使用索引集合替代KEYS命令（避免阻塞）</li>
     *   <li>分片执行：将聚合桶按时间或ID分片刷写</li>
     *   <li>监控指标：聚合桶数量、刷写耗时、失败率</li>
     * </ul>
     *
     * <p>异常处理：</p>
     * <ul>
     *   <li>单个字段失败：跳过，保留字段下一轮重试</li>
     *   <li>整个桶失败：保留桶，下一轮继续处理</li>
     *   <li>不影响其他桶的正常刷写</li>
     * </ul>
     */
    @Scheduled(fixedDelay = 1000L)
    public void flush() {
        // 简化实现：扫描所有聚合桶键（生产建议使用索引集合替代 KEYS）
        Set<String> keys = redis.keys("agg:" + CounterSchema.SCHEMA_ID + ":*");
        if (keys.isEmpty()) {
            return;
        }

        for (String aggKey : keys) {
            Map<Object, Object> entries = redis.opsForHash().entries(aggKey);
            if (entries.isEmpty()) {
                continue;
            }
            // 解析 etype/eid 以定位 SDS key
            String[] parts = aggKey.split(":", 4); // agg:schema:etype:eid
            if (parts.length < 4) {
                continue;
            }

            String cntKey = CounterKeys.sdsKey(parts[2], parts[3]);

            for (Map.Entry<Object, Object> e : entries.entrySet()) {
                String field = String.valueOf(e.getKey());
                // 增量
                long delta;
                try {
                    delta = Long.parseLong(String.valueOf(e.getValue()));
                } catch (NumberFormatException nfe) {
                    continue;
                }
                if (delta == 0) continue;
                int idx;

                try {
                    idx = Integer.parseInt(field);
                } catch (NumberFormatException nfe) {
                    continue;
                }

                try {
                    redis.execute(incrScript, List.of(cntKey),
                            String.valueOf(CounterSchema.SCHEMA_LEN),
                            String.valueOf(CounterSchema.FIELD_SIZE),
                            String.valueOf(idx),
                            String.valueOf(delta));
                    // 成功后删除该字段，避免重复加算
                    redis.opsForHash().delete(aggKey, field);
                } catch (Exception ex) {
                    // 留存字段，下一轮重试
                }
            }
            // 如 Hash 已为空，删除聚合桶Key
            // 目的：降低键空间噪音，避免后续无效扫描
            Long size = redis.opsForHash().size(aggKey);
            if (size == 0L) {
                redis.delete(aggKey);
            }
        }
    }

    private static final String INCR_FIELD_LUA = """
            
            local cntKey = KEYS[1]
            local schemaLen = tonumber(ARGV[1])
            local fieldSize = tonumber(ARGV[2]) -- 固定为4
            local idx = tonumber(ARGV[3])
            local delta = tonumber(ARGV[4])
            
            local function read32be(s, off)
              local b = {string.byte(s, off+1, off+4)}
              local n = 0
              for i=1,4 do n = n * 256 + b[i] end
              return n
            end
            
            local function write32be(n)
              local t = {}
              for i=4,1,-1 do t[i] = n % 256; n = math.floor(n/256) end
              return string.char(unpack(t))
            end
            
            local cnt = redis.call('GET', cntKey)
            if not cnt then cnt = string.rep(string.char(0), schemaLen * fieldSize) end
            local off = idx * fieldSize
            local v = read32be(cnt, off) + delta
            if v < 0 then v = 0 end
            local seg = write32be(v)
            cnt = string.sub(cnt, 1, off) .. seg .. string.sub(cnt, off+fieldSize+1)
            redis.call('SET', cntKey, cnt)
            return 1
            """;
}