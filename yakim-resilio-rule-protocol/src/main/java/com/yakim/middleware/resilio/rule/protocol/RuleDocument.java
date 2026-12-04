package com.yakim.middleware.resilio.rule.protocol;

import com.yakim.middleware.resilio.core.CircuitPolicy;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.RateLimit;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * 单资源 LOCAL 发布协议；时长统一为纳秒，禁止隐式单位或多资源部分应用。
 */
public record RuleDocument(List<Resource> policies) {
    public RuleDocument {
        policies = List.copyOf(policies);
        if (policies.size() != 1) throw new IllegalArgumentException("本 schema 仅支持单资源快照");
        policies.get(0).compile();
    }

    public static void key(String value) {
        if (value == null || !value.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("作用域或 keyId 格式不合法");
        }
    }

    public LocalPolicy compile() {
        return policies.get(0).compile();
    }

    public record Scope(String workspace, String environment, String application) {
        public Scope {
            key(workspace);
            key(environment);
            key(application);
        }
    }

    public record Resource(String resourceKey, String policyId, String mode, int maxConcurrentCalls,
                           List<Rate> rateRules, Circuit circuit) {
        public Resource {
            Objects.requireNonNull(resourceKey);
            Objects.requireNonNull(policyId);
            if (!"LOCAL".equals(mode)) throw new IllegalArgumentException("本 schema 仅支持 LOCAL");
            rateRules = List.copyOf(rateRules);
        }

        public LocalPolicy compile() {
            return new LocalPolicy(resourceKey, policyId, maxConcurrentCalls,
                    rateRules.stream().map(Rate::compile).toList(), circuit == null ? null : circuit.compile());
        }
    }

    public record Rate(String policyId, long permits, long periodNanos, int burst) {
        LocalPolicy.RateRule compile() {
            return new LocalPolicy.RateRule(policyId, new RateLimit(permits, Duration.ofNanos(periodNanos), burst));
        }
    }

    public record Circuit(CircuitPolicy.WindowType windowType, int windowSize, long bucketNanos, int minCalls,
                          int failureRateBps, int slowCallRateBps, long slowCallNanos, long openNanos,
                          long openJitterNanos, int halfOpenMaxCalls, long halfOpenMaxNanos) {
        CircuitPolicy compile() {
            return new CircuitPolicy(windowType, windowSize, Duration.ofNanos(bucketNanos), minCalls,
                    failureRateBps, slowCallRateBps, Duration.ofNanos(slowCallNanos), Duration.ofNanos(openNanos),
                    Duration.ofNanos(openJitterNanos), halfOpenMaxCalls, Duration.ofNanos(halfOpenMaxNanos));
        }
    }
}
