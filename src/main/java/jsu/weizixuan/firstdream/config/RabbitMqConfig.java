package jsu.weizixuan.firstdream.config;

import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.Objects;

/**
 * @Title: RabbitMqConfig
 * @Author  魏子轩
 * @Package jsu.weizixuan.firstdream.config
 * @Date  2026/1/10 12:08
 * @description: RabbitMq配置
*/
@Configuration
@Slf4j
public class RabbitMqConfig {
    @Resource
    private ConnectionFactory connectionFactory;

    @Bean
    public RabbitTemplate createRabbitTemplate() {
        RabbitTemplate rabbitTemplate = new RabbitTemplate();
        rabbitTemplate.setConnectionFactory(connectionFactory);
        // 开启消息确认
        rabbitTemplate.setMandatory(true);
        // 消息确认
        rabbitTemplate.setConfirmCallback((correlationData, ack, cause) -> {
            if (!ack) {
                log.error("【消息发送失败】:correlationData({}),ack({}),cause({})", correlationData, ack, cause);
                if (correlationData!=null&&correlationData.getReturned()!=null){
                    rabbitTemplate.convertAndSend(correlationData.getReturned().getRoutingKey(), correlationData.getReturned().getMessage());
                }else{
                    log.error("【消息重发失败】:correlationData({})",correlationData);
                }
            }else{
                log.info("【消息发送成功】:correlationData({}),ack({}),cause({})", correlationData, ack, cause);
            }
        });
        return rabbitTemplate;
    }

    @Bean("batchContainerFactory")
    public SimpleRabbitListenerContainerFactory batchFactory(ConnectionFactory cf) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(cf);
        // 重点：开启 List 型参数
        factory.setBatchListener(true);
        factory.setConsumerBatchEnabled(true);
        // 十秒内没有数据再入队列，也执行
        factory.setReceiveTimeout(1000L*10);
        // 批量接收20条数据
        factory.setBatchSize(50);
        // 预取数量
        factory.setPrefetchCount(100);
        // 手动确认
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        return factory;
    }


    @Bean("singleContainerFactory")
    public SimpleRabbitListenerContainerFactory singleFactory(ConnectionFactory cf) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(cf);
        // 关闭批量接收,单条接收
        factory.setConsumerBatchEnabled(false);
        factory.setBatchListener(false);
        // 预取数量
        factory.setPrefetchCount(10);
        // 手动确认
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        return factory;
    }
}
