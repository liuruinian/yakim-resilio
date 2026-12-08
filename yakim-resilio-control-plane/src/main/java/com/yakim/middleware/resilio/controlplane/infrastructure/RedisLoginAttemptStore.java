package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.LoginAttemptStore;
import java.time.Duration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** 登录失败计数的 Redis 实现：INCR + EXPIRE，窗口一到自动消失。 */
@Component
@Profile("local-integration")
public class RedisLoginAttemptStore implements LoginAttemptStore {
    private static final String PREFIX = "resilio:login:fail:";

    private final StringRedisTemplate template;

    public RedisLoginAttemptStore(StringRedisTemplate template) {
        this.template = template;
    }

    @Override
    public int current(String username) {
        String value = template.opsForValue().get(PREFIX + username);
        return value == null ? 0 : Integer.parseInt(value);
    }

    @Override
    public int recordFailure(String username, int windowSeconds) {
        String key = PREFIX + username;
        Long count = template.opsForValue().increment(key);
        // 只在第一次失败时设过期，后续失败不续期——避免攻击者靠持续尝试把窗口无限延长。
        if (count != null && count == 1) {
            template.expire(key, Duration.ofSeconds(windowSeconds));
        }
        return count == null ? 1 : count.intValue();
    }

    @Override
    public void clear(String username) {
        template.delete(PREFIX + username);
    }
}
