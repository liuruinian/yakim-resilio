package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.ReleaseApprovalGate;

/**
 * 用审批表实现的发布闸门。
 * <p>
 * 判定条件：同一 action、同一目标、**同一内容摘要**，且状态为 APPROVED。
 * 三者缺一不可——只按 action+target 放行，等于批准一个目标之后，任何内容都能往上发。
 */
public final class JdbcReleaseApprovalGate implements ReleaseApprovalGate {
    private final ApprovalMapper mapper;

    public JdbcReleaseApprovalGate(ApprovalMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void requireApproved(String action, String targetRef, String payloadHash) {
        if (payloadHash == null || payloadHash.isBlank()) {
            // 无法证明「批的是什么」时不能放行。
            throw new CommandRejected(CommandRejected.Kind.INVALID, "APPROVAL_HASH_REQUIRED");
        }
        if (mapper.approvedHashes(action, targetRef, payloadHash).isEmpty()) {
            throw new CommandRejected(CommandRejected.Kind.FORBIDDEN, "APPROVAL_REQUIRED");
        }
    }
}
