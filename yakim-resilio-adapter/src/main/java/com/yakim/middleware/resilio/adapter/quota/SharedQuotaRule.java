package com.yakim.middleware.resilio.adapter.quota;

import java.util.Objects;

/**
 * 一个资源键对应的共享配额规则。
 * <p>
 * 阈值不在这里：权威参数由 Redis 配置键承载，规则只声明「这个资源受哪条共享配额保护、
 * 权威不可用时怎么办」。因此改阈值不需要重新下发规则。
 */
public record SharedQuotaRule(SharedQuotaRef ref, QuotaFailurePolicy failurePolicy) {
    public SharedQuotaRule {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(failurePolicy, "failurePolicy");
    }
}
