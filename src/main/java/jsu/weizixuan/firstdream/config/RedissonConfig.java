package jsu.weizixuan.firstdream.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redisson 配置类 - 仅用于分布式锁功能
 *
 * 重要：此配置不会影响 Spring Data Redis 的 RedisTemplate 连接工厂
 * Redisson 独立管理自己的连接，专门用于分布式锁、限流等功能
 */
@Configuration
public class RedissonConfig {

    @Value("${counter.rebuild.lock.watchdog-ms:30000}")
    private long lockWatchdogMs;

    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(RedisProperties redisProperties) {
        Config config = new Config();

        // 配置 Redisson 的锁看门狗超时，用于自动续约锁
        config.setLockWatchdogTimeout(lockWatchdogMs);

        // 配置单机 Redis 连接地址
        String address = "redis://" + redisProperties.getHost() + ":" + redisProperties.getPort();
        SingleServerConfig single = config.useSingleServer()
                .setAddress(address)
                .setDatabase(redisProperties.getDatabase())
                .setConnectionPoolSize(5)           // 限制连接池大小
                .setConnectionMinimumIdleSize(1)     // 最小空闲连接
                .setIdleConnectionTimeout(10000)     // 空闲连接超时
                .setConnectTimeout(10000)            // 连接超时
                .setTimeout(3000)                    // 响应超时
                .setRetryAttempts(3)                 // 重试次数
                .setRetryInterval(1500);             // 重试间隔

        // 设置密码（如果配置了）
        if (redisProperties.getPassword() != null && !redisProperties.getPassword().isEmpty()) {
            single.setPassword(redisProperties.getPassword());
        }

        return Redisson.create(config);
    }
}