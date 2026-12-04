package com.yakim.middleware.resilio.spring;

import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.LocalGuard;
import com.yakim.middleware.resilio.core.LocalPolicy;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 启动期固定策略来源：构造时一次性建好 Guard 并复用，不逐请求创建，也不提供运行期重建入口。
 * 仅用于本地/应急场景；生产日常规则必须走签名发布链路，避免出现第二个规则管理入口。
 */
public final class FixedPolicySource implements GovernancePolicySource {
    private final Map<String, LocalGuard> guards;

    public FixedPolicySource(Map<String, LocalGuard> guards) {
        var copy = new LinkedHashMap<String, LocalGuard>();
        guards.forEach((key, guard) -> {
            if (!guard.policy().resourceKey().equals(key)) {
                throw new IllegalArgumentException("资源键与策略不一致: " + key);
            }
            if (copy.put(key, guard) != null) throw new IllegalArgumentException("资源键重复: " + key);
        });
        this.guards = Map.copyOf(copy);
    }

    public static FixedPolicySource of(java.util.Collection<LocalGuard> guards) {
        var map = new LinkedHashMap<String, LocalGuard>();
        for (LocalGuard guard : guards) map.put(guard.policy().resourceKey(), guard);
        return new FixedPolicySource(map);
    }

    @Override
    public Optional<Admission> acquire(String resourceKey) {
        LocalGuard guard = guards.get(resourceKey);
        return guard == null ? Optional.empty() : Optional.of(guard.tryAcquire());
    }

    @Override
    public Optional<String> policyId(String resourceKey) {
        LocalGuard guard = guards.get(resourceKey);
        return guard == null ? Optional.empty() : Optional.of(guard.policy().policyId());
    }

    public Set<String> resourceKeys() {
        return guards.keySet();
    }

    public Optional<LocalPolicy> policy(String resourceKey) {
        LocalGuard guard = guards.get(resourceKey);
        return guard == null ? Optional.empty() : Optional.of(guard.policy());
    }
}
