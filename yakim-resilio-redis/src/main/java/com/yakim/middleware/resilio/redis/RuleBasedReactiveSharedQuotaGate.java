package com.yakim.middleware.resilio.redis;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaEvents;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.core.RateLimit;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Function;
import reactor.core.publisher.Mono;

/**
 * 响应式版本：按规则自带的故障策略分派到对应的 {@link ReactiveSharedQuotaGuard}。
 * <p>
 * 不能统一用一种策略：声明 LOCAL_FALLBACK 的规则若被当成 FAIL_CLOSED 执行，
 * Redis 抖动就会把普通业务全部拒掉；反过来把登录防刷当成 FAIL_OPEN，
 * 抖动期间等于完全没有防护。两种偏差都不会报错。
 * <p>
 * 降级路径是纯 CPU 的本地 GCRA 计算，可以直接在 event loop 上完成，不需要切换调度器。
 */
public final class RuleBasedReactiveSharedQuotaGate {
    private final Map<QuotaFailurePolicy, ReactiveSharedQuotaGuard> guards;

    public RuleBasedReactiveSharedQuotaGate(SharedQuotaKeys keys, ReactiveSharedQuotaStore store,
                                            Function<SharedQuotaRef, RateLimit> fallbackRates) {
        this(keys, store, fallbackRates, SharedQuotaEvents.none());
    }
    
    public RuleBasedReactiveSharedQuotaGate(SharedQuotaKeys keys, ReactiveSharedQuotaStore store,
                                            Function<SharedQuotaRef, RateLimit> fallbackRates,
                                            SharedQuotaEvents events) {
        Map<QuotaFailurePolicy, ReactiveSharedQuotaGuard> built = new EnumMap<>(QuotaFailurePolicy.class);
        // 缺少保底速率时不静静放量：保留 LOCAL_FALLBACK，判定会落到“未配置”而拒绝。
        Function<SharedQuotaRef, RateLimit> rates = fallbackRates == null ? ref -> null : fallbackRates;
        for (QuotaFailurePolicy policy : QuotaFailurePolicy.values()) {
            built.put(policy, new ReactiveSharedQuotaGuard(keys, store,
                    new SharedQuotaFailureHandler(keys, policy,
                            policy == QuotaFailurePolicy.LOCAL_FALLBACK ? rates : null, events)));
        }
        this.guards = Map.copyOf(built);
    }

    public Mono<QuotaDecision> decide(SharedQuotaRule rule, String subject) {
        return guards.get(rule.failurePolicy()).decide(rule.ref(), subject);
    }
}
