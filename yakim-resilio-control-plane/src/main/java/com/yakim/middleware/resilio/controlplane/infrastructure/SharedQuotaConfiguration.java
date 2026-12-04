package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.app.SharedQuotaService;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSink;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaStore;
import com.yakim.middleware.resilio.redis.RedisSharedQuotaStore;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator;
import com.yakim.middleware.resilio.redis.SharedQuotaKeys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 共享配额的装配。默认关闭（属性缺失即不装配），
 * 以免既有本地联调环境因为「没有 Redis」而启动失败。
 * <p>
 * 开启后要求同时提供 Redis 客户端与主体 HMAC 密钥：缺任何一个都直接启动失败，
 * 而不是退化成「配置能发布但永远投不出去」。
 */
@Configuration
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.shared-quota", name = "enabled", havingValue = "true")
public class SharedQuotaConfiguration {

    @Bean
    public SharedQuotaStore sharedQuotaStore(SharedQuotaMapper mapper) {
        return new SharedQuotaJdbcStore(mapper);
    }

    @Bean
    public SharedQuotaSink sharedQuotaSink(StringRedisTemplate redisTemplate,
                                           @Value("${resilio.shared-quota.subject-secret}") String subjectSecret) {
        SharedQuotaKeys keys = SharedQuotaKeys.ofBase64Secret(subjectSecret);
        return new SharedQuotaRedisSink(new SharedQuotaEvaluator(keys, new RedisSharedQuotaStore(redisTemplate)));
    }

    @Bean
    public SharedQuotaService sharedQuotaService(SharedQuotaStore store, SharedQuotaSink sink) {
        return new SharedQuotaService(store, sink);
    }
}
