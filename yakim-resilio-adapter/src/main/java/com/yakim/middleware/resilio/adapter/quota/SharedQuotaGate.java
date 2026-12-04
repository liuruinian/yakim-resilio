package com.yakim.middleware.resilio.adapter.quota;

/**
 * 按主体判定共享配额的抽象。
 * <p>
 * 刻意不引用任何 Redis 或 Spring 类型：Servlet、WebFlux、Gateway 三种适配器共用同一份
 * 判定语义，而具体实现（Redis、内存或空实现）只决定「权威在哪里」。
 */
@FunctionalInterface
public interface SharedQuotaGate {
    /**
     * @param rule    命中的共享配额规则，携带该规则的故障策略，因此不同资源可以有不同取舍
     * @param subject 已由适配器解析出的主体标识；调用方保证非空
     * @return 判定结果，永不为 null
     */
    QuotaDecision decide(SharedQuotaRule rule, String subject);

    /** 未接入共享配额时的空实现：一律放行，且不伪装成已受保护。 */
    static SharedQuotaGate passthrough() {
        return (rule, subject) -> new QuotaDecision.Allowed(0);
    }
}
