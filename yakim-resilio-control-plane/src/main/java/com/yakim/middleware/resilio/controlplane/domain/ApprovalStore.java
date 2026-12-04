package com.yakim.middleware.resilio.controlplane.domain;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/** 审批持久化端口。 */
public interface ApprovalStore {
    void insert(ApprovalRequest request);

    Optional<ApprovalRequest> find(UUID id);

    /**
     * 条件更新：只有当前仍是 PENDING 才会生效。
     * <p>
     * 返回 false 表示已被别人决策（或已过期）——并发两个审批人时，必须恰好一个拿到 true。
     * 把这个判定放在存储层而不是应用层，是因为「先查再写」的间隙里第二个审批人一定会挤进来。
     */
    boolean decide(UUID id, ApprovalState state, String approver, String note, boolean selfApproved, Instant at);
}
