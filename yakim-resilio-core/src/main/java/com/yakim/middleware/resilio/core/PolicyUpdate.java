package com.yakim.middleware.resilio.core;

import java.util.Objects;

/**
 * 参数更新结果；正常冲突不构造异常，拒绝时 snapshot 仍为当前有效版本。
 */
public record PolicyUpdate(Status status, PolicySnapshot snapshot) {
    public PolicyUpdate {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(snapshot, "snapshot");
    }

    public boolean applied() {
        return status == Status.APPLIED;
    }

    public enum Status {APPLIED, REVISION_CONFLICT, UNSUPPORTED_CHANGE, DEBT_OVERFLOW, REVISION_EXHAUSTED}
}
