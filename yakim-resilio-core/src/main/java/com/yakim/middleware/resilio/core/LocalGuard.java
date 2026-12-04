package com.yakim.middleware.resilio.core;

import java.util.Objects;

/**
 * 固定资源的本地准入切片：并发 → 速率 → Lease。
 * 由接入方按稳定资源预建并复用，禁止按请求、用户或原始 URL 创建。
 * 当前不包含熔断、subject、OBSERVE、动态发布或共享配额，不可替代完整 Admission Pipeline。
 */
public final class LocalGuard {
    private final LocalPolicy policy;
    private final ConcurrencyGate gate;
    private final GcraLimiter[] limiters;
    private final Admission.Rejected concurrencyRejection;

    public LocalGuard(LocalPolicy policy, NanoClock clock) {
        this.policy = Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(clock, "clock");
        this.gate = new ConcurrencyGate(policy.maxConcurrentCalls());
        this.limiters = policy.rateRules().stream()
                .map(rule -> new GcraLimiter(rule.limit(), clock)).toArray(GcraLimiter[]::new);
        this.concurrencyRejection = new Admission.Rejected(
                Admission.Reason.CONCURRENCY_LIMITED, policy.policyId(), 0);
    }

    public Admission tryAcquire() {
        if (!gate.tryAcquire()) {
            return concurrencyRejection;
        }
        boolean transferred = false;
        try {
            for (int i = 0; i < limiters.length; i++) {
                long wait = limiters[i].tryAcquire();
                if (wait > 0) {
                    return new Admission.Rejected(Admission.Reason.RATE_LIMITED,
                            policy.rateRules().get(i).policyId(), wait);
                }
            }
            Admission result = new Admission.Allowed(new Lease(gate));
            transferred = true;
            return result;
        } finally {
            // 后续拒绝或异常只退并发；已经扣除的速率额度不退款。
            if (!transferred) {
                gate.release();
            }
        }
    }

    public LocalPolicy policy() {
        return policy;
    }

    public int activeCalls() {
        return gate.activeCalls();
    }
}
