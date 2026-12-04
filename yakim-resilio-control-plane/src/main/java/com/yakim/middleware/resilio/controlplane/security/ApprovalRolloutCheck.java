package com.yakim.middleware.resilio.controlplane.security;

/**
 * 审批强制前置的配置守卫。
 * <p>
 * 存在的理由：`enforce-release` 只在 `approval.enabled=true` 时才会注册闸门 bean。
 * 如果运维只打开了 `enforce-release`，发布链路照常放行，而控制台和变更单上写着"审批已生效"——
 * 这类「看起来开了、实际没开」的配置错误比直接崩溃危险得多。所以它在启动期就要炸。
 */
public final class ApprovalRolloutCheck {
    /** 作为 bean 注册用；本身无状态，只承载启动期校验。 */
    public ApprovalRolloutCheck() { }

    public static void validate(boolean enabled, boolean enforceRelease) {
        if (enforceRelease && !enabled) {
            throw new IllegalStateException(
                    "resilio.approval.enforce-release=true 但 resilio.approval.enabled=false："
                            + "审批闸门不会被注册，发布将绕过审批。请同时打开 resilio.approval.enabled。");
        }
    }
}
