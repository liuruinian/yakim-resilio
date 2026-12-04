package com.yakim.middleware.resilio.adapter.quota;

import java.util.Map;
import java.util.Optional;

/** 资源键到共享配额规则的映射；未命中表示该资源不受共享配额保护。 */
@FunctionalInterface
public interface SharedQuotaRuleSource {
    Optional<SharedQuotaRule> ruleFor(String resourceKey);

    static SharedQuotaRuleSource of(Map<String, SharedQuotaRule> rules) {
        Map<String, SharedQuotaRule> snapshot = Map.copyOf(rules);
        return resourceKey -> Optional.ofNullable(snapshot.get(resourceKey));
    }

    static SharedQuotaRuleSource empty() {
        return resourceKey -> Optional.empty();
    }
}
