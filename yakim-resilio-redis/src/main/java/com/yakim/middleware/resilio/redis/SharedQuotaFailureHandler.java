package com.yakim.middleware.resilio.redis;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaEvents;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.core.GcraLimiter;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.RateLimit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 共享配额不可用时的降级决策。
 * <p>
 * 三种策略的取舍完全不同：登录防刷要求 FAIL_CLOSED，普通业务用 LOCAL_FALLBACK，
 * FAIL_OPEN 只允许经审批的资源。{@code LOCAL_FALLBACK} 必须显式配置独立保底速率，
 * 不能沿用共享速率——那会让每个实例都以全量速率放量。
 */
public final class SharedQuotaFailureHandler {
    private static final int DEFAULT_FALLBACK_CAPACITY = 10_000;

    private final SharedQuotaKeys keys;
    private final QuotaFailurePolicy policy;
    private final Function<SharedQuotaRef, RateLimit> fallbackRates;
    private final NanoClock clock;
    private final int fallbackCapacity;
    private final SharedQuotaEvents events;
    private final ConcurrentHashMap<String, GcraLimiter> fallbackLimiters = new ConcurrentHashMap<>();
    
    public SharedQuotaFailureHandler(SharedQuotaKeys keys, QuotaFailurePolicy policy,
                                     Function<SharedQuotaRef, RateLimit> fallbackRates) {
        this(keys, policy, fallbackRates, NanoClock.system(), DEFAULT_FALLBACK_CAPACITY, SharedQuotaEvents.none());
    }
    
    public SharedQuotaFailureHandler(SharedQuotaKeys keys, QuotaFailurePolicy policy,
                                     Function<SharedQuotaRef, RateLimit> fallbackRates,
                                     SharedQuotaEvents events) {
        this(keys, policy, fallbackRates, NanoClock.system(), DEFAULT_FALLBACK_CAPACITY, events);
    }
    
    SharedQuotaFailureHandler(SharedQuotaKeys keys, QuotaFailurePolicy policy,
                              Function<SharedQuotaRef, RateLimit> fallbackRates,
                              NanoClock clock, int fallbackCapacity, SharedQuotaEvents events) {
        if (policy == null) throw new IllegalArgumentException("必须显式选择故障策略");
        if (policy == QuotaFailurePolicy.LOCAL_FALLBACK && fallbackRates == null) {
            throw new IllegalArgumentException("LOCAL_FALLBACK 必须配置独立的每实例保底速率");
        }
        if (fallbackCapacity <= 0) throw new IllegalArgumentException("保底账目上限必须为正数");
        if (events == null) throw new IllegalArgumentException("events 不能为 null，用 SharedQuotaEvents.none()");
        this.keys = keys;
        this.policy = policy;
        this.fallbackRates = fallbackRates;
        this.clock = clock;
        this.fallbackCapacity = fallbackCapacity;
        this.events = events;
    }

    public QuotaFailurePolicy policy() {
        return policy;
    }

    /** 降级放行时本地保底的当前条目数，用于诊断内存占用。 */
    public int fallbackSubjects() {
        return fallbackLimiters.size();
    }

    public QuotaDecision handle(SharedQuotaRef ref, String subject, Throwable cause) {
        String reason = cause instanceof SharedQuotaUnavailableException        
                ? cause.getMessage() : cause.getClass().getSimpleName();        
        QuotaDecision decision = switch (policy) {
            case FAIL_CLOSED -> new QuotaDecision.Rejected("SHARED_QUOTA_UNAVAILABLE");
            case FAIL_OPEN -> new QuotaDecision.Degraded("FAIL_OPEN:" + reason);
            case LOCAL_FALLBACK -> localFallback(ref, subject, reason);
        };
        // 只有「降级放行」需要事件：拒绝和 LIMITED 在响应里本来就有信号，
        // 降级放行与正常放行完全同构，没有事件就等于静默失控。
        if (decision instanceof QuotaDecision.Degraded) {
            events.degraded(ref, policy);
        }
        return decision;
    }

    private QuotaDecision localFallback(SharedQuotaRef ref, String subject, String reason) {
        RateLimit rate = fallbackRates.apply(ref);
        if (rate == null) {
            // 配置缺失时不能悄悄放行，只能拒绝。
            return new QuotaDecision.Rejected("LOCAL_FALLBACK_NOT_CONFIGURED");
        }
        String key = keys.stateKey(ref, subject);
        GcraLimiter limiter = limiterFor(key, rate);
        if (limiter == null) {
            return new QuotaDecision.Rejected("LOCAL_FALLBACK_CAPACITY_EXHAUSTED");
        }
        long waitNanos = limiter.tryAcquire();
        return waitNanos == 0
                ? new QuotaDecision.Degraded("LOCAL_FALLBACK:" + reason)
                : new QuotaDecision.Limited(waitNanos);
    }

    /** 只在降级路径上走锁，准入热路径不受影响；满容后拒绝新主体而不是淘汰已有桶。 */
    private GcraLimiter limiterFor(String key, RateLimit rate) {
        GcraLimiter existing = fallbackLimiters.get(key);
        if (existing != null) return existing;
        synchronized (fallbackLimiters) {
            existing = fallbackLimiters.get(key);
            if (existing != null) return existing;
            if (fallbackLimiters.size() >= fallbackCapacity) return null;
            GcraLimiter created = new GcraLimiter(rate, clock);
            fallbackLimiters.put(key, created);
            return created;
        }
    }
}
