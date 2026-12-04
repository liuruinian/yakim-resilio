package com.yakim.middleware.resilio.webflux;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import reactor.core.publisher.Mono;

/**
 * 响应式共享配额门面。与阻塞版语义相同，但必须返回 Mono：
 * 实现可以在 event loop 上做非阻塞 Redis 调用，绝不能在这里 block。
 * <p>
 * 收的是整条规则而不是 ref，因为每条规则自带故障策略（登录防刷用 FAIL_CLOSED、
 * 普通业务用 LOCAL_FALLBACK），门面需要据此选择降级方式。
 */
@FunctionalInterface
public interface ReactiveSharedQuotaGate {
    Mono<QuotaDecision> decide(SharedQuotaRule rule, String subject);

    /** 未接入共享配额时的空实现：一律放行，且不伪装成已受保护。 */
    static ReactiveSharedQuotaGate passthrough() {
        return (rule, subject) -> Mono.just(new QuotaDecision.Allowed(0));
    }
}
