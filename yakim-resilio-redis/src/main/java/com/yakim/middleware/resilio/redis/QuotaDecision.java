package com.yakim.middleware.resilio.redis;

/** 共享配额的判定结果；与内核 Admission 分开，因为这里没有需要在业务结束后释放的占用。 */
public sealed interface QuotaDecision {
    /** 由 Redis 权威判定放行，附带生效的配置 epoch。 */
    record Allowed(long epoch) implements QuotaDecision { }

    /** 权威确认额度不足；等待值来自 Redis 侧时钟，不能与本地时钟混算。 */
    record Limited(long retryAfterNanos) implements QuotaDecision { }

    /** 权威不可用，已按策略降级放行；此时不再保证全局总量。 */
    record Degraded(String reason) implements QuotaDecision { }

    /** 拒绝：或权威不可用且策略要求关闭，或降级保底额度已用尽。 */
    record Rejected(String reason) implements QuotaDecision { }

    default boolean admitted() {
        return this instanceof Allowed || this instanceof Degraded;
    }
}
