package com.yakim.middleware.resilio.core;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 启动期不可变本地策略；空速率列表表示仅并发保护，最多八条速率规则按 AND 执行。 */
public record LocalPolicy(String resourceKey, String policyId, int maxConcurrentCalls,
                          List<RateRule> rateRules) {
    public LocalPolicy {
        validateKey(resourceKey);
        validateKey(policyId);
        if (maxConcurrentCalls <= 0) {
            throw new IllegalArgumentException("并发阈值必须为正值");
        }
        rateRules = List.copyOf(rateRules);
        if (rateRules.size() > 8) {
            throw new IllegalArgumentException("每资源最多八条速率规则");
        }
        var ids = new HashSet<String>();
        for (RateRule rule : rateRules) {
            if (!ids.add(rule.policyId())) {
                throw new IllegalArgumentException("速率规则 ID 重复");
            }
        }
    }

    public record RateRule(String policyId, RateLimit limit) {
        public RateRule {
            validateKey(policyId);
            Objects.requireNonNull(limit, "limit");
        }
    }

    private static void validateKey(String key) {
        Objects.requireNonNull(key, "key");
        if (key.isBlank() || key.length() > 200 || key.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("标识必须非空、不含控制字符且长度不超过 200");
        }
    }
}
