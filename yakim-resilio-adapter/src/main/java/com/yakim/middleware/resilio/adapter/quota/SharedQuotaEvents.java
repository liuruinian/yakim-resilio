package com.yakim.middleware.resilio.adapter.quota;

/**
 * 共享配额的可观测出口。
 * <p>
 * 只承载「降级放行」这一个信号：权威不可用时按策略放行（FAIL_OPEN / LOCAL_FALLBACK 放行），
 * 此时不再保证全局总量。这是唯一<b>静默</b>的失控路径——FAIL_CLOSED 的拒绝和 LIMITED
 * 都会以明确的拒绝响应出现，运维看得见；降级放行响应与正常放行完全同构，没有事件就
 * 等于没有任何信号。
 * <p>
 * 刻意不引入 Micrometer 等具体指标库：adapter 不依赖任何指标框架，
 * 由宿主（starter）把事件桥接到自己的指标系统。
 */
@FunctionalInterface
public interface SharedQuotaEvents {

    /**
     * 权威不可用时按策略降级放行。
     *
     * @param ref    命中的共享配额
     * @param policy 实际生效的故障策略（Degraded 只可能来自 FAIL_OPEN 或 LOCAL_FALLBACK 放行）
     */
    void degraded(SharedQuotaRef ref, QuotaFailurePolicy policy);

    /** 未接入指标时的空实现：静默丢弃，不影响判定路径。 */
    static SharedQuotaEvents none() {
        return (ref, policy) -> { };
    }
}
