package com.yakim.middleware.resilio.controlplane.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * 审批请求。
 * <p>
 * {@code payloadHash} 是「被批准的内容」的摘要：批准时必须回传并匹配。
 * 只有 action 没有 hash 的审批等于批准一个意图，提交人可以批完之后把内容换掉。
 */
public record ApprovalRequest(UUID id, String action, String targetRef, String payloadHash,
                              String reason, String requester, String approver, ApprovalState state,
                              String decidedReason, boolean selfApproved,
                              Instant createdAt, Instant decidedAt, Instant expiresAt) {

    public ApprovalRequest {
        if (action == null || action.isBlank()) throw new IllegalArgumentException("action 不能为空");
        if (payloadHash == null || payloadHash.isBlank()) throw new IllegalArgumentException("payloadHash 不能为空");
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("提交原因不能为空");
        if (requester == null || requester.isBlank()) throw new IllegalArgumentException("提交人不能为空");
        if (state == null) throw new IllegalArgumentException("state 不能为空");
        targetRef = targetRef == null ? "" : targetRef;
        decidedReason = decidedReason == null ? "" : decidedReason;
    }

    /** 已过期（按调用方提供的当前时间判定，不依赖数据库时钟）。 */
    public boolean expiredAt(Instant now) {
        return state == ApprovalState.PENDING && now.isAfter(expiresAt);
    }

    public ApprovalRequest withState(ApprovalState next, String decidedBy, String note, boolean self,
                                     Instant at) {
        return new ApprovalRequest(id, action, targetRef, payloadHash, reason, requester, decidedBy, next,
                note, self, createdAt, at, expiresAt);
    }
}
