package com.yakim.middleware.resilio.redis;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import org.springframework.dao.DataAccessException;

/**
 * 共享配额准入的对外入口：正常决策 + 按规则声明的故障策略降级。
 * <p>
 * 只吞掉「权威不可用」这一类失败：Redis 访问异常与配置语义异常。参数错误、
 * 未知返回码等编码缺陷必须原样抛出，否则会被静默降级掩盖。
 */
public final class SharedQuotaGuard {
    private final SharedQuotaEvaluator evaluator;
    private final SharedQuotaFailureHandler failures;

    public SharedQuotaGuard(SharedQuotaEvaluator evaluator, SharedQuotaFailureHandler failures) {
        this.evaluator = evaluator;
        this.failures = failures;
    }

    public QuotaDecision decide(SharedQuotaRef ref, String subject) {
        try {
            return evaluator.decide(ref, subject);
        } catch (SharedQuotaUnavailableException | DataAccessException failure) {
            return failures.handle(ref, subject, failure);
        }
    }

    /** 投影属于控制面写入，不做降级：失败必须让调用方重新读取现存 epoch。 */
    public SharedQuotaEvaluator.PublishOutcome publish(SharedQuotaRef ref, SharedQuotaConfig next,
                                                       long expectedEpoch) {
        return evaluator.publish(ref, next, expectedEpoch);
    }

    public QuotaFailurePolicy policy() {
        return failures.policy();
    }
}
