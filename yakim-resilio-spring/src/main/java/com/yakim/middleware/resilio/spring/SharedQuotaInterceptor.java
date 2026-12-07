package com.yakim.middleware.resilio.spring;

import com.yakim.middleware.resilio.adapter.RejectionCode;
import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaResponseMark;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaGate;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 主体级跨 Pod 共享配额准入。必须排在本地准入之后：
 * 本地已拒绝的请求不应该再消耗一份全局额度。
 * <p>
 * 只对「本地准入命中的资源 + 显式配置了共享规则」的请求生效。未配置规则即不干预，
 * 也不对外宣称已受共享配额保护。
 * <p>
 * 本拦截器不取额、不持有 Lease，因此不需要 afterCompletion 释放；
 * 本地 Lease 仍由 {@link GovernedInterceptor} 完成，且拒绝信号会被视为取消而非依赖失败。
 */
public final class SharedQuotaInterceptor implements HandlerInterceptor {
    /** @deprecated 用 {@link com.yakim.middleware.resilio.adapter.quota.QuotaResponseMark#HEADER}。 */
    @Deprecated
    public static final String DEGRADED_HEADER =
            com.yakim.middleware.resilio.adapter.quota.QuotaResponseMark.HEADER;

    private final GovernedResources resources;
    private final SharedQuotaRuleSource rules;
    private final SharedQuotaGate gate;
    private final SubjectResolver subjects;
    private final boolean failOnMissingSubject;

    public SharedQuotaInterceptor(GovernedResources resources, SharedQuotaRuleSource rules,
                                  SharedQuotaGate gate, SubjectResolver subjects,
                                  boolean failOnMissingSubject) {
        this.resources = resources;
        this.rules = rules;
        this.gate = gate;
        this.subjects = subjects;
        this.failOnMissingSubject = failOnMissingSubject;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Optional<GovernedResources.Match> match = resources.resolve(request, handler);
        if (match.isEmpty()) return true;
        Optional<SharedQuotaRule> rule = rules.ruleFor(match.get().resourceKey());
        if (rule.isEmpty()) return true;

        String subject = subjects.resolve(request);
        if (subject == null || subject.isBlank()) {
            // 不做匿名回落：缺主体就等于没有维度，静默放行会让总量控制名存实亡。
            if (failOnMissingSubject) {
                throw new GovernedRejectionException(RejectionCode.SUBJECT_MISSING, 0);
            }
            return true;
        }

        QuotaDecision decision = gate.decide(rule.get(), subject);
        if (decision.admitted()) {
            // Degraded（权威不可用但按策略放行）也走这里：此时不再保证全局总量。
            // 必须让调用方看见这个状态——响应头是最便宜也最不可能被忽略的出口。
            if (decision instanceof QuotaDecision.Degraded degraded) {
                response.setHeader(QuotaResponseMark.HEADER, QuotaResponseMark.policyOf(degraded.reason()));
            }
            return true;
        }
        if (decision instanceof QuotaDecision.Limited limited) {
            throw new GovernedRejectionException(RejectionCode.RATE_LIMITED, limited.retryAfterNanos());
        }
        throw new GovernedRejectionException(RejectionCode.SHARED_QUOTA_UNAVAILABLE, 0);
    }
}
