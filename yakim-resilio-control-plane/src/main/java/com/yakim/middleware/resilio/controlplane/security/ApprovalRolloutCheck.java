package com.yakim.middleware.resilio.controlplane.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审批强制前置的配置守卫。
 * <p>
 * 存在的理由：`enforce-release` 只在 `approval.enabled=true` 时才会注册闸门 bean。
 * 如果运维只打开了 `enforce-release`，发布链路照常放行，而控制台和变更单上写着"审批已生效"——
 * 这类「看起来开了、实际没开」的配置错误比直接崩溃危险得多。所以它在启动期就要炸。
 */
public final class ApprovalRolloutCheck {
    private static final Logger LOG = LoggerFactory.getLogger(ApprovalRolloutCheck.class);

    /** 作为 bean 注册用；本身无状态，只承载启动期校验。 */
    public ApprovalRolloutCheck() { }

    public static void validate(boolean enabled, boolean enforceRelease) {
        if (enforceRelease && !enabled) {
            throw new IllegalStateException(
                    "resilio.approval.enforce-release=true 但 resilio.approval.enabled=false："
                            + "审批闸门不会被注册，发布将绕过审批。请同时打开 resilio.approval.enabled。");
        }
        // 反方向的假安全：审批接口可用但发布不拦。这一状态已实测能直接发版成功（202），
        // 而错误只体现在配置里，没人会去读，所以至少要在启动日志里显式喊一声。
        if (enabled && !enforceRelease) {
            LOG.warn("resilio.approval.enabled=true 但 enforce-release=false："
                    + "审批可以提交和批准，但发布不会因此被拦，任何持有 release:write 的主体都能直接发版。"
                    + "若这就是当前的灰度阶段，请忽略；否则请同时打开 resilio.approval.enforce-release。");
        }
    }
}
