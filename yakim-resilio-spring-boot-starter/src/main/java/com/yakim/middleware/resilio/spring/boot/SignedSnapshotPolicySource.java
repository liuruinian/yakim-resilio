package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime;
import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import java.util.Optional;
import java.util.Set;

/**
 * 复用签名发布链路的策略来源：资源集合由当前快照决定。
 * 快照未就绪或不包含该资源时返回空，由适配层按 fail-on-missing-policy 决定拒绝或放行。
 */
final class SignedSnapshotPolicySource implements GovernancePolicySource {
    private final SignedPolicyRuntime runtime;

    SignedSnapshotPolicySource(SignedPolicyRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public Optional<Admission> acquire(String requested) {
        if (!runtime.view().ready() || !runtime.resourceKeys().contains(requested)) return Optional.empty();
        try {
            return Optional.of(runtime.tryAcquire(requested));
        } catch (IllegalStateException notReady) {
            // 快照在检查与取额之间失效：按无有效策略处理，不静默放行。
            return Optional.empty();
        }
    }

    @Override
    public long revision() {
        return runtime.view().revision();
    }

    /** 当前快照内的资源键，供诊断与断言使用。 */
    Set<String> resourceKeys() {
        return runtime.resourceKeys();
    }
}
