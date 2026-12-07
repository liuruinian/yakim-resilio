package com.yakim.middleware.resilio.redis;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaEvents;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaGate;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.core.RateLimit;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Function;

/**
 * 按规则自带的故障策略分派到对应的 {@link SharedQuotaGuard}。
 * <p>
 * 三种策略共享同一个权威来源与同一份本地保底速率函数，只是「权威不可用时怎么办」不同，
 * 因此每条共享规则可以独立选择，不需要为不同策略搭多套客户端。
 */
public final class RuleBasedSharedQuotaGate implements SharedQuotaGate {
    private final Map<QuotaFailurePolicy, SharedQuotaGuard> guards;

    public RuleBasedSharedQuotaGate(SharedQuotaEvaluator evaluator, SharedQuotaKeys keys,
                                    Function<SharedQuotaRef, RateLimit> fallbackRates) {
        this(evaluator, keys, fallbackRates, SharedQuotaEvents.none());
    }

    public RuleBasedSharedQuotaGate(SharedQuotaEvaluator evaluator, SharedQuotaKeys keys,
                                    Function<SharedQuotaRef, RateLimit> fallbackRates,
                                    SharedQuotaEvents events) {
        Map<QuotaFailurePolicy, SharedQuotaGuard> built = new EnumMap<>(QuotaFailurePolicy.class);
        // 缺少保底速率时不能静默放量：保留 LOCAL_FALLBACK，但判定会落到“未配置”而拒绝。
        Function<SharedQuotaRef, RateLimit> rates = fallbackRates == null ? ref -> null : fallbackRates;
        for (QuotaFailurePolicy policy : QuotaFailurePolicy.values()) {
            built.put(policy, new SharedQuotaGuard(evaluator,
                    new SharedQuotaFailureHandler(keys, policy,
                            policy == QuotaFailurePolicy.LOCAL_FALLBACK ? rates : null, events)));
        }
        this.guards = Map.copyOf(built);
    }

    @Override
    public QuotaDecision decide(SharedQuotaRule rule, String subject) {
        return guards.get(rule.failurePolicy()).decide(rule.ref(), subject);
    }
}
