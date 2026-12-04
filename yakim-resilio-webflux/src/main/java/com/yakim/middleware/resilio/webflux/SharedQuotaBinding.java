package com.yakim.middleware.resilio.webflux;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import java.util.Objects;

/**
 * 把「主体级共享配额」这一整套依赖打成一个参数。
 * <p>
 * 不逐项加构造器参数的原因：{@link GovernedWebFilter} 与网关过滤器都要用它，
 * 而且四个组件必须一起出现——少一个就会出现「配了规则却不生效」的静默失效。
 */
public record SharedQuotaBinding(SharedQuotaRuleSource rules, ReactiveSharedQuotaGate gate,
                                 ReactiveSubjectResolver subjects, boolean failOnMissingSubject) {
    public SharedQuotaBinding {
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(gate, "gate");
        Objects.requireNonNull(subjects, "subjects");
    }
}
