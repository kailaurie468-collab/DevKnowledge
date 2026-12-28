package com.devknowledge.service.redis;

import lombok.Data;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.time.Duration;

/**
 * 可选响应式 Redis 基础设施配置。
 * <p>
 * 默认 {@code app.redis.enabled=false}（且 application.yml 已排除 Spring Data Redis 自动配置）：
 * 不创建任何 Lettuce 连接或 Redis Bean，应用零外部依赖启动，所有缓存/锁/队列自动降级为纯本地实现。
 * 仅当显式开启 {@code app.redis.enabled=true} 时按需装配 {@link ReactiveRedisConnectionFactory}
 * 与 {@link ReactiveStringRedisTemplate}。
 */
@Configuration
@EnableConfigurationProperties(RedisInfraConfig.RedisInfraProperties.class)
public class RedisInfraConfig {

    @Data
    @ConfigurationProperties(prefix = "app.redis")
    public static class RedisInfraProperties {
        /** 是否启用 L2 响应式 Redis（默认 false） */
        private boolean enabled = false;
        private String host = "127.0.0.1";
        private int port = 6379;
        private String password = "";
        private int database = 0;
        private long timeoutMs = 2000L;
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.redis", name = "enabled", havingValue = "true")
    public ReactiveRedisConnectionFactory reactiveRedisConnectionFactory(RedisInfraProperties props) {
        RedisStandaloneConfiguration standalone = new RedisStandaloneConfiguration(props.getHost(), props.getPort());
        standalone.setDatabase(props.getDatabase());
        if (props.getPassword() != null && !props.getPassword().isBlank()) {
            standalone.setPassword(RedisPassword.of(props.getPassword()));
        }

        LettuceClientConfiguration clientConfig = LettuceClientConfiguration.builder()
                .commandTimeout(Duration.ofMillis(Math.max(200L, props.getTimeoutMs())))
                .shutdownTimeout(Duration.ofMillis(100L))
                .build();

        LettuceConnectionFactory factory = new LettuceConnectionFactory(standalone, clientConfig);
        // 避免启动瞬间因 Redis 短暂不可达直接阻塞或中断应用启动
        factory.setValidateConnection(false);
        return factory;
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.redis", name = "enabled", havingValue = "true")
    public ReactiveStringRedisTemplate reactiveStringRedisTemplate(ReactiveRedisConnectionFactory factory) {
        return new ReactiveStringRedisTemplate(factory);
    }
}
