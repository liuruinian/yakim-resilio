package com.yakim.middleware.resilio.redis;

import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 基于 {@link StringRedisTemplate} 的阻塞实现。
 * <p>
 * 使用 EVAL 而非 EVALSHA：脚本全文每次下发，换来「确定只执行一次」的语义，
 * 不必在 NOSCRIPT 之后判断是否已执行再重发。热路径若要改成 EVALSHA 缓存，
 * 必须连同 NOSCRIPT 的一次性重试一起改，不能只换命令。
 */
public final class RedisSharedQuotaStore implements SharedQuotaStore {
    private static final DefaultRedisScript<String> EVALUATE_SCRIPT =
            new DefaultRedisScript<>(SharedQuotaScripts.EVALUATE, String.class);
    private static final DefaultRedisScript<Long> PROJECT_SCRIPT =
            new DefaultRedisScript<>(SharedQuotaScripts.PROJECT, Long.class);

    private final StringRedisTemplate template;

    public RedisSharedQuotaStore(StringRedisTemplate template) {
        this.template = template;
    }

    @Override
    public long[] evaluate(String configKey, String stateKey) {
        String raw = template.execute(EVALUATE_SCRIPT, List.of(configKey, stateKey));
        return SharedQuotaScripts.parsePair(raw);
    }

    @Override
    public long project(String configKey, long expectedEpoch, SharedQuotaConfig next) {
        Long code = template.execute(PROJECT_SCRIPT, List.of(configKey),
                Long.toString(expectedEpoch), Long.toString(next.epoch()),
                Long.toString(next.permits()), Long.toString(next.periodMicros()),
                Integer.toString(next.burst()), next.tag());
        if (code == null) throw new SharedQuotaUnavailableException("EMPTY_PROJECTION_RESULT");
        return code;
    }
}
