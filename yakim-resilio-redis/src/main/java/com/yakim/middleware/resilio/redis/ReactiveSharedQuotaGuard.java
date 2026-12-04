package com.yakim.middleware.resilio.redis;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import org.springframework.dao.DataAccessException;
import reactor.core.publisher.Mono;

/**
 * 响应式入口：在 event loop 上只做非阻塞 Redis 调用；降级逻辑是纯本地计算，
 * 因此可以直接在同一个线程上完成，不需要切到 boundedElastic。
 */
public final class ReactiveSharedQuotaGuard {
    private final SharedQuotaKeys keys;
    private final ReactiveSharedQuotaStore store;
    private final SharedQuotaFailureHandler failures;

    public ReactiveSharedQuotaGuard(SharedQuotaKeys keys, ReactiveSharedQuotaStore store,
                                    SharedQuotaFailureHandler failures) {
        this.keys = keys;
        this.store = store;
        this.failures = failures;
    }

    public Mono<QuotaDecision> decide(SharedQuotaRef ref, String subject) {
        // defer 保证参数校验与键编码发生在订阅时，且不会在方法入口同步抛异常。
        return Mono.defer(() -> {
            String configKey = keys.configKey(ref);
            String stateKey = keys.stateKey(ref, subject);
            return store.evaluate(configKey, stateKey)
                    .map(result -> SharedQuotaEvaluator.interpret(ref, result))
                    .onErrorResume(SharedQuotaUnavailableException.class,
                            failure -> Mono.just(failures.handle(ref, subject, failure)))
                    .onErrorResume(DataAccessException.class,
                            failure -> Mono.just(failures.handle(ref, subject, failure)));
        });
    }

    public Mono<Long> publish(SharedQuotaRef ref, SharedQuotaConfig next, long expectedEpoch) {
        return Mono.defer(() -> store.project(keys.configKey(ref), expectedEpoch, next));
    }
}
