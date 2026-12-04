package com.yakim.middleware.resilio.spring;

import com.yakim.middleware.resilio.core.Admission;

import java.util.Optional;

/**
 * 策略来源；不具备动态能力的来源在启动期构建不可变 Guard。
 * 返回 empty 表示当前没有该资源的有效策略，适配层据此决定拒绝或放行，不做隐式兜底。
 */
@FunctionalInterface
public interface GovernancePolicySource {
    Optional<Admission> acquire(String resourceKey);

    /**
     * 已知策略 ID 时返回，供注解声明的 policyId 做漂移校验；未知则不校验。
     */
    default Optional<String> policyId(String resourceKey) {
        return Optional.empty();
    }

    /**
     * 本地 revision，仅用于诊断；未实现时返回 -1。
     */
    default long revision() {
        return -1L;
    }
}
