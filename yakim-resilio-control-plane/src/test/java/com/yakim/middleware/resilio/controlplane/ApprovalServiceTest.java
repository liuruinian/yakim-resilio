package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.app.ApprovalService;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalRequest;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalState;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalStore;
import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 审批状态机：四眼原则、内容摘要、终态不可变、惰性过期。 */
class ApprovalServiceTest {
    private static final String HASH = "a".repeat(64);
    private static final String REQUESTER = "user-42";
    private static final String APPROVER = "user-7";

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-06-01T00:00:00Z"));
    private final FakeStore store = new FakeStore();

    @Test
    void submitStartsPendingWithRequesterAndDeadline() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "release:create", "revision-9", "例行发布", HASH);

        assertEquals(ApprovalState.PENDING, request.state());
        assertEquals(REQUESTER, request.requester());
        assertEquals(now.get().plus(Duration.ofHours(24)), request.expiresAt());
        assertEquals("例行发布", request.reason());
    }

    @Test
    void selfApprovalIsForbiddenByDefault() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "quota:publish", "prod/login/sms", "调额", HASH);

        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> service.approve(request.id(), REQUESTER, "我同意", HASH));
        assertEquals(CommandRejected.Kind.FORBIDDEN, rejected.kind());
        assertEquals("SELF_APPROVAL_FORBIDDEN", rejected.getMessage());
        assertEquals(ApprovalState.PENDING, store.find(request.id()).orElseThrow().state(),
                "被拒的自审不能改变状态");
    }

    @Test
    void emergencySelfApprovalRequiresAReason() {
        ApprovalService service = service(true);
        ApprovalRequest request = service.submit(REQUESTER, "release:create", "revision-9", "线上故障", HASH);

        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> service.approve(request.id(), REQUESTER, "  ", HASH));
        assertEquals("SELF_APPROVAL_REASON_REQUIRED", rejected.getMessage());

        ApprovalRequest approved = service.approve(request.id(), REQUESTER, "P1 故障紧急放行", HASH);
        assertEquals(ApprovalState.APPROVED, approved.state());
        assertTrue(approved.selfApproved(), "应急自审必须被显式标记，事后可筛");
    }

    @Test
    void approvalMustMatchTheSubmittedContent() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "release:create", "revision-9", "例行发布", HASH);

        CommandRejected changed = assertThrows(CommandRejected.class,
                () -> service.approve(request.id(), APPROVER, "同意", "b".repeat(64)));
        assertEquals("PAYLOAD_CHANGED", changed.getMessage(), "摘要不符说明内容被换过，不能批");

        CommandRejected missing = assertThrows(CommandRejected.class,
                () -> service.approve(request.id(), APPROVER, "同意", null));
        assertEquals("PAYLOAD_CHANGED", missing.getMessage());
    }

    @Test
    void rejectionRequiresAReasonButNotAContentHash() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "quota:publish", "prod/login/sms", "调额", HASH);

        CommandRejected noReason = assertThrows(CommandRejected.class,
                () -> service.reject(request.id(), APPROVER, ""));
        assertEquals("REJECTION_REASON_REQUIRED", noReason.getMessage());

        ApprovalRequest rejected = service.reject(request.id(), APPROVER, "阈值偏高，先压测");
        assertEquals(ApprovalState.REJECTED, rejected.state());
        assertEquals(APPROVER, rejected.approver());
        assertFalse(rejected.selfApproved());
    }

    @Test
    void terminalStateCannotBeDecidedTwice() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "release:create", "revision-9", "例行发布", HASH);
        service.approve(request.id(), APPROVER, "同意", HASH);

        CommandRejected again = assertThrows(CommandRejected.class,
                () -> service.reject(request.id(), APPROVER, "反悔"));
        assertEquals("ALREADY_DECIDED", again.getMessage());
    }

    @Test
    void expiredRequestIsRejectedLazilyAndMarkedExpired() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "release:create", "revision-9", "例行发布", HASH);
        now.set(now.get().plus(Duration.ofHours(25)));   // 超过 24h 有效期，且没有定时任务参与

        CommandRejected expired = assertThrows(CommandRejected.class,
                () -> service.approve(request.id(), APPROVER, "同意", HASH));
        assertEquals(CommandRejected.Kind.CONFLICT, expired.kind());
        assertEquals("APPROVAL_EXPIRED", expired.getMessage());
        assertEquals(ApprovalState.EXPIRED, store.find(request.id()).orElseThrow().state());
    }

    @Test
    void losingAConcurrentDecisionIsReportedAsAlreadyDecided() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "release:create", "revision-9", "例行发布", HASH);
        // 模拟另一个审批人抢先把行改掉：条件更新必然失败。
        store.decide(request.id(), ApprovalState.APPROVED, "user-99", "先到", false, now.get());

        CommandRejected lost = assertThrows(CommandRejected.class,
                () -> service.approve(request.id(), APPROVER, "同意", HASH));
        assertEquals("ALREADY_DECIDED", lost.getMessage());
    }

    @Test
    void missingRequestIsNotFound() {
        ApprovalService service = service(false);
        CommandRejected missing = assertThrows(CommandRejected.class,
                () -> service.approve(UUID.randomUUID(), APPROVER, "同意", HASH));
        assertEquals(CommandRejected.Kind.NOT_FOUND, missing.kind());
    }

    @Test
    void everyDecisionIsAuditedIncludingDenials() {
        ApprovalService service = service(false);
        ApprovalRequest request = service.submit(REQUESTER, "release:create", "revision-9", "例行发布", HASH);
        assertThrows(CommandRejected.class, () -> service.approve(request.id(), REQUESTER, "自批", HASH));
        service.approve(request.id(), APPROVER, "同意", HASH);

        assertEquals(List.of("user-42|approval:submit|GRANTED|release:create",
                        "user-42|approval:decide|DENIED|SELF_APPROVAL_FORBIDDEN",
                        "user-7|approval:decide|GRANTED|APPROVED"),
                store.audits);
    }

    @Test
    void ttlMustBePositive() {
        assertThrows(IllegalArgumentException.class,
                () -> new ApprovalService(store, store, false, Duration.ZERO));
    }

    private ApprovalService service(boolean allowSelfApproval) {
        return new ApprovalService(store, store, allowSelfApproval, Duration.ofHours(24), now::get);
    }

    /** 同时充当审计存储与审批存储；条件更新语义与 SQL 实现一致。 */
    private static final class FakeStore implements ApprovalStore, AuditStore {
        private final Map<UUID, ApprovalRequest> rows = new LinkedHashMap<>();
        private final List<String> audits = new ArrayList<>();

        @Override
        public void insert(ApprovalRequest request) {
            rows.put(request.id(), request);
        }

        @Override
        public Optional<ApprovalRequest> find(UUID id) {
            return Optional.ofNullable(rows.get(id));
        }

        @Override
        public boolean decide(UUID id, ApprovalState state, String approver, String note,
                              boolean selfApproved, Instant at) {
            ApprovalRequest current = rows.get(id);
            // 只有仍然 PENDING 才能变——这正是 SQL 里 WHERE state='PENDING' 的语义。
            if (current == null || current.state() != ApprovalState.PENDING) return false;
            rows.put(id, current.withState(state, approver, note, selfApproved, at));
            return true;
        }

        @Override
        public void record(String actor, String action, String result, String reason) {
            audits.add(actor + "|" + action + "|" + result + "|" + reason);
        }
    }
}
