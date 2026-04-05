package jsu.weizixuan.firstdream.module.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import jsu.weizixuan.firstdream.constant.RabbitMqConstant;
import jsu.weizixuan.firstdream.module.counter.schema.CounterKeys;
import jsu.weizixuan.firstdream.module.counter.schema.CounterSchema;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 灾难场景下的计数重建消费者：基于 earliest 回放历史事件，直接折叠到 SDS。
 * 默认关闭，仅当 counter.rebuild.enabled=true 时启用。
 */
@Service
@Slf4j
@ConditionalOnProperty(name = "counter.rebuild.enabled", havingValue = "true")
public class CounterRebuildConsumer {

    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> incrScript;

    public CounterRebuildConsumer(ObjectMapper objectMapper, StringRedisTemplate redis) {
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.incrScript = new DefaultRedisScript<>();
        this.incrScript.setResultType(Long.class);
        this.incrScript.setScriptText(INCR_FIELD_LUA); // 复用与聚合刷写一致的原子折叠脚本
    }

    /**
     * 消费历史计数事件并直接刷写到SDS（灾难恢复场景）。
     *
     * <p>与CounterAggregationConsumer的区别：</p>
     * <ul>
     *   <li>聚合消费者：写入Hash聚合桶，定时刷写到SDS</li>
     *   <li>重建消费者：直接操作SDS，跳过聚合层</li>
     * </ul>
     *
     * <p>使用场景：</p>
     * <ul>
     *   <li>SDS数据全部丢失后的灾难恢复</li>
     *   <li>从历史事件回放重建计数</li>
     *   <li>数据迁移和修复</li>
     * </ul>
     *
     * <p>配置要求：</p>
     * <ul>
     *   <li>需启用配置：counter.rebuild.enabled=true</li>
     *   <li>RabbitMQ消费者从earliest位点开始消费</li>
     *   <li>单独的队列和路由键</li>
     * </ul>
     *
     * <p>注意事项：</p>
     * <ul>
     *   <li>默认关闭，避免影响正常业务</li>
     *   <li>仅用于灾备场景，不适合日常运行</li>
     *   <li>回放期间会占用大量系统资源</li>
     * </ul>
     *
     * @param message RabbitMQ消息（包含CounterEvent的JSON）
     * @param channel RabbitMQ通道
     * @throws Exception 反序列化或Redis操作异常
     */
    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(name = RabbitMqConstant.COUNTER_REBUILD_QUEUE, durable = "true"),
            exchange = @Exchange(name = RabbitMqConstant.COUNTER_EXCHANGE),
            key = {RabbitMqConstant.COUNTER_REBUILD_ROUTING_KEY}
    ), containerFactory = "singleContainerFactory")
    public void onMessage(Message message, Channel channel) throws Exception {
        // 灾备场景：从最早位点回放历史事件，直接折叠到 SDS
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
        String cntKey = CounterKeys.sdsKey(evt.getEntityType(), evt.getEntityId());
        try {
            redis.execute(incrScript, List.of(cntKey),
                    String.valueOf(CounterSchema.SCHEMA_LEN),
                    String.valueOf(CounterSchema.FIELD_SIZE),
                    String.valueOf(evt.getIdx()),
                    String.valueOf(evt.getDelta()));
            // 写入成功后提交位点，避免重复回放
            channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
        } catch (Exception ex) {
            // 不提交位点以便重试
        }
    }

    // 复用与聚合消费者一致的原子计数折叠脚本
    private static final String INCR_FIELD_LUA = """
         -- 计数器字段原子递增脚本
         local cntKey = KEYS[1]                     -- 计数器在Redis中的键名
         local schemaLen = tonumber(ARGV[1])        -- 计数器模式长度（字段总数）
         local fieldSize = tonumber(ARGV[2])        -- 每个字段的字节大小（固定为4字节）
         local idx = tonumber(ARGV[3])              -- 要更新的字段索引位置
         local delta = tonumber(ARGV[4])            -- 要增加的数值（可为负数）
    
         -- 从大端序字节串中读取32位整数（高位字节在前）
         local function read32be(s, off)
           local b = {string.byte(s, off+1, off+4)} -- 获取从off+1到off+4位置的字节
           local n = 0
           for i=1,4 do
             n = n * 256 + b[i]                     -- 将4个字节转换为整数
           end
           return n
         end
    
         -- 将整数转换为大端序字节串
         local function write32be(n)
           local t = {}
           for i=4,1,-1 do                          -- 从低位到高位提取字节
             t[i] = n % 256;
             n = math.floor(n/256)                  -- 右移8位
           end
           return string.char(unpack(t))            -- 将字节数组转为字符串
         end

         -- 获取当前计数器值，如果不存在则初始化为零填充的字符串
         local cnt = redis.call('GET', cntKey)
         if not cnt then
           cnt = string.rep(string.char(0), schemaLen * fieldSize)  -- 创建全零填充的字符串
         end

         local off = idx * fieldSize                -- 计算目标字段在字符串中的偏移量
         local v = read32be(cnt, off) + delta       -- 读取当前值并加上增量
         if v < 0 then
           v = 0                                    -- 防止出现负数
         end

         local seg = write32be(v)                   -- 将新值转换为字节串
         -- 更新指定位置的字段：原字符串的前面部分 + 新字段值 + 后面部分
         cnt = string.sub(cnt, 1, off) .. seg .. string.sub(cnt, off+fieldSize+1)
         redis.call('SET', cntKey, cnt)             -- 将更新后的字符串保存回Redis
         return 1                                   -- 返回执行成功标识
    
    """;
}