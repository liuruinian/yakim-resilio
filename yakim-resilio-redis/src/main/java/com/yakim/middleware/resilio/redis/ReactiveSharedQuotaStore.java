package com.yakim.middleware.resilio.redis;

import java.util.List;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import reactor.core.publisher.Mono;

/**
 * 响应式实现：只在 event loop 上发起非阻塞命令，绝不 {@code block()}。
 * 与阻塞实现共用同一份脚本与结果形状，避免两侧判定语义漂移。
 */
public final class ReactiveSharedQuotaStore {
    private static final DefaultRedisScript<String> EVALUATE_SCRIPT =
            new DefaultRedisScript<>(SharedQuotaScripts.EVALUATE, String.class);
    private static final DefaultRedisScript<Long> PROJECT_SCRIPT =
            new DefaultRedisScript<>(SharedQuotaScripts.PROJECT, Long.class);

    private final ReactiveStringRedisTemplate template;

    public ReactiveSharedQuotaStore(ReactiveStringRedisTemplate template) {
        this.template = template;
    }

    public Mono<long[]> evaluate(String configKey, String stateKey) {
        return template.execute(EVALUATE_SCRIPT, List.of(configKey, stateKey), List.of())
                .next()
                .map(SharedQuotaScripts::parsePair);
    }

    public Mono<Long> project(String configKey, long expectedEpoch, SharedQuotaConfig next) {
        return template.execute(PROJECT_SCRIPT, List.of(configKey), List.of(
                        Long.toString(expectedEpoch), Long.toString(next.epoch()),
                        Long.toString(next.permits()), Long.toString(next.periodMicros()),
                        Integer.toString(next.burst()), next.tag()))
                .next()
                .switchIfEmpty(Mono.error(() -> new SharedQuotaUnavailableException("EMPTY_PROJECTION_RESULT")));
    }
}
