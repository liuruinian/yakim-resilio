package com.yakim.middleware.resilio.controlplane.domain;

/** 审批状态。终态不可再变更，由 {@link ApprovalStore#decide} 的条件更新保证。 */
public enum ApprovalState {
    PENDING,
    APPROVED,
    REJECTED,
    /** 过期由决策/查询时惰性判定，不依赖定时任务。 */
    EXPIRED;

    public boolean terminal() {
        return this != PENDING;
    }
}
