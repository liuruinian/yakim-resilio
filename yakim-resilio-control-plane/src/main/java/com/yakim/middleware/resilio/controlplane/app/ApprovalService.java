package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.ApprovalRequest;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalState;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalStore;
import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * 审批状态机。
 * <p>
 * 只有一件事需要审批人亲自动手：**确认被批准的内容没变**。因此批准必须回传提交时的
 * 内容摘要，摘要不符一律拒绝——否则「批准 A、执行 B」只要在批准后改一次载荷就能完成，
 * 而审计里看不出任何异常。
 * <p>
 * 批准只置状态，不执行发布：执行仍需要一个 release:write 调用。把「批准」和「执行」
 * 合成一步，等于审批人间接拿到了执行权，四眼原则就形同虚设。
 */
public final class ApprovalService {
    private static final String SUBMIT = "approval:submit";
    private static final String DECIDE = "approval:decide";

    private final ApprovalStore store;
    private final AuditStore audit;
    private final boolean allowSelfApproval;
    private final Duration ttl;
    private final Supplier<Instant> clock;

    public ApprovalService(ApprovalStore store, AuditStore audit, boolean allowSelfApproval, Duration ttl) {
        this(store, audit, allowSelfApproval, ttl, Instant::now);
    }

    public ApprovalService(ApprovalStore store, AuditStore audit, boolean allowSelfApproval, Duration ttl,
                           Supplier<Instant> clock) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("审批有效期必须为正值");
        }
        this.store = store;
        this.audit = audit == null ? AuditStore.NOOP : audit;
        this.allowSelfApproval = allowSelfApproval;
        this.ttl = ttl;
        this.clock = clock;
    }

    public ApprovalRequest submit(String requester, String action, String targetRef, String reason,
                                  String payloadHash) {
        Instant now = clock.get();
        ApprovalRequest request = new ApprovalRequest(UUID.randomUUID(), action, targetRef, payloadHash,
                reason, requester, null, ApprovalState.PENDING, "", false, now, null, now.plus(ttl));
        store.insert(request);
        audit.record(requester, SUBMIT, "GRANTED", action);
        return request;
    }

    /** 查询时也惰性过期：否则接口会一直显示一个早就该失效的 PENDING。 */
    public java.util.Optional<ApprovalRequest> find(UUID id) {
        java.util.Optional<ApprovalRequest> found = store.find(id);
        if (found.isEmpty()) return java.util.Optional.empty();
        ApprovalRequest current = found.get();
        Instant now = clock.get();
        if (!current.expiredAt(now)) return found;
        store.decide(id, ApprovalState.EXPIRED, "system", "EXPIRED", false, now);
        return store.find(id);
    }

    public ApprovalRequest approve(UUID id, String approver, String note, String expectedPayloadHash) {
        return decide(id, approver, true, note, expectedPayloadHash);
    }

    public ApprovalRequest reject(UUID id, String approver, String note) {
        return decide(id, approver, false, note, null);
    }

    private ApprovalRequest decide(UUID id, String approver, boolean approve, String note, String expectedPayloadHash) {
        Instant now = clock.get();
        ApprovalRequest current = store.find(id).orElseThrow(
                () -> new CommandRejected(CommandRejected.Kind.NOT_FOUND, "APPROVAL_NOT_FOUND"));

        if (current.expiredAt(now)) {
            // 惰性过期：即使没有调度器，也不可能批一个早就该失效的请求。
            store.decide(id, ApprovalState.EXPIRED, approver, "EXPIRED", false, now);
            audit.record(approver, DECIDE, "DENIED", "APPROVAL_EXPIRED");
            throw new CommandRejected(CommandRejected.Kind.CONFLICT, "APPROVAL_EXPIRED");
        }
        if (current.state().terminal()) {
            audit.record(approver, DECIDE, "DENIED", "ALREADY_DECIDED");
            throw new CommandRejected(CommandRejected.Kind.CONFLICT, "ALREADY_DECIDED");
        }

        boolean self = approver != null && approver.equals(current.requester());
        if (self) {
            if (!allowSelfApproval) {
                audit.record(approver, DECIDE, "DENIED", "SELF_APPROVAL_FORBIDDEN");
                throw new CommandRejected(CommandRejected.Kind.FORBIDDEN, "SELF_APPROVAL_FORBIDDEN");
            }
            // 应急通道必须留下原因，否则事后无法区分「紧急处置」和「图省事」。
            if (note == null || note.isBlank()) {
                audit.record(approver, DECIDE, "DENIED", "SELF_APPROVAL_REASON_REQUIRED");
                throw new CommandRejected(CommandRejected.Kind.INVALID, "SELF_APPROVAL_REASON_REQUIRED");
            }
        }
        if (!approve && (note == null || note.isBlank())) {
            audit.record(approver, DECIDE, "DENIED", "REJECTION_REASON_REQUIRED");
            throw new CommandRejected(CommandRejected.Kind.INVALID, "REJECTION_REASON_REQUIRED");
        }
        // 批准时校验内容摘要；驳回不需要，因为驳回了什么都不会执行。
        if (approve && !current.payloadHash().equals(expectedPayloadHash)) {
            audit.record(approver, DECIDE, "DENIED", "PAYLOAD_CHANGED");
            throw new CommandRejected(CommandRejected.Kind.CONFLICT, "PAYLOAD_CHANGED");
        }

        ApprovalState next = approve ? ApprovalState.APPROVED : ApprovalState.REJECTED;
        boolean applied = store.decide(id, next, approver, note == null ? "" : note, self, now);
        if (!applied) {
            // 条件更新失败：另一个审批人已经先到了。
            audit.record(approver, DECIDE, "DENIED", "ALREADY_DECIDED");
            throw new CommandRejected(CommandRejected.Kind.CONFLICT, "ALREADY_DECIDED");
        }
        audit.record(approver, DECIDE, "GRANTED", (self ? "self-approved:" : "") + next.name());
        return current.withState(next, approver, note == null ? "" : note, self, now);
    }
}
