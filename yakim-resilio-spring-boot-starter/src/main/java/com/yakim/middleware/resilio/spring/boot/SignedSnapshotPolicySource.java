package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime;
import com.yakim.middleware.resilio.spring.GovernancePolicySource;

import java.util.Optional;

/**
 * 复用签名发布链路的策略来源：只暴露单个资源键，避免把多资源快照当作已支持能力。
 * 快照未就绪时返回空，由适配层按 fail-on-missing-policy 决定拒绝或放行。
 */
final class SignedSnapshotPolicySource implements GovernancePolicySource {
    private final SignedPolicyRuntime runtime;
    private final String resourceKey;

    SignedSnapshotPolicySource(SignedPolicyRuntime runtime, String resourceKey) {
        this.runtime = runtime;
        this.resourceKey = resourceKey;
    }

    @Override
    public Optional<Admission> acquire(String requested) {
        if (!resourceKey.equals(requested) || !runtime.view().ready()) return Optional.empty();
        try {
            return Optional.of(runtime.tryAcquire());
        } catch (IllegalStateException notReady) {
            // 快照在检查与取额之间失效：按无有效策略处理，不静默放行。
            return Optional.empty();
        }
    }

    @Override
    public long revision() {
        return runtime.view().revision();
    }
}
