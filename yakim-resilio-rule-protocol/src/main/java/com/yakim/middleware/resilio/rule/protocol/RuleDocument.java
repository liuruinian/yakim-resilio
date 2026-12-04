package com.yakim.middleware.resilio.rule.protocol;

import com.yakim.middleware.resilio.core.CircuitPolicy;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.RateLimit;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * LOCAL 发布协议；一份快照可包含多个资源，但必须整体应用。
 * schemaVersion 1 为单资源，2 为多资源；两者共用本结构，资源数上限为 {@link #MAX_RESOURCES}。
 * 时长统一为纳秒，禁止隐式单位；未知模式在构造期即失败，不做部分解释。
 */
public record RuleDocument(List<Resource> policies) {
    public static final int MAX_RESOURCES = 32;

    public RuleDocument {
        policies = List.copyOf(policies);
        if (policies.isEmpty()) throw new IllegalArgumentException("快照至少包含一个资源");
        if (policies.size() > MAX_RESOURCES) throw new IllegalArgumentException("单快照资源数超过上限");
        var keys = new HashSet<String>();
        for (Resource resource : policies) {
            if (!keys.add(resource.resourceKey())) throw new IllegalArgumentException("资源键重复");
            resource.compile();
        }
    }

    /** schemaVersion 1 的调用方可用的严格单资源校验。 */
    public LocalPolicy compile() {
        if (policies.size() != 1) throw new IllegalArgumentException("快照包含多个资源，请使用 compileAll");
        return policies.get(0).compile();
    }

    public Map<String, LocalPolicy> compileAll() {
        var compiled = new LinkedHashMap<String, LocalPolicy>(policies.size() * 2);
        for (Resource resource : policies) compiled.put(resource.resourceKey(), resource.compile());
        return Map.copyOf(compiled);
    }

    public static void key(String value) {
        if (value == null || !value.matches("[A-Za-z0-9._-]{1,64}")) {
            throw new IllegalArgumentException("作用域或 keyId 格式不合法");
        }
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
            // 资源键与策略 ID 的格式由 core 的 LocalPolicy 统一校验，避免相对 v1 收紧已有数据。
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
        public Rate {
            Objects.requireNonNull(policyId);
        }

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
