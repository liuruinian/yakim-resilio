package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.ApprovalRequest;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalState;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalStore;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.sql.Timestamp;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 基于 {@link ApprovalMapper} 的实现；行→领域对象的转换集中在这里。 */
public final class ApprovalJdbcStore implements ApprovalStore {
    private final ApprovalMapper mapper;

    public ApprovalJdbcStore(ApprovalMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void insert(ApprovalRequest request) {
        mapper.insert(request.id(), request.action(), request.targetRef(), request.payloadHash(),
                request.reason(), request.requester(), request.expiresAt());
    }

    @Override
    public Optional<ApprovalRequest> find(UUID id) {
        Map<String, Object> row = mapper.find(id);
        return row == null ? Optional.empty() : Optional.of(toRequest(row));
    }

    @Override
    public boolean decide(UUID id, ApprovalState state, String approver, String note,
                          boolean selfApproved, Instant at) {
        // 只有 PENDING 才能迁移：并发两个审批人时这里恰好返回一次 true。
        return mapper.decide(id, state, approver, note, selfApproved, at) > 0;
    }

    private static ApprovalRequest toRequest(Map<String, Object> row) {
        return new ApprovalRequest(
                UUID.fromString(text(row, "id")),
                text(row, "action"),
                text(row, "target_ref"),
                text(row, "payload_hash"),
                text(row, "reason"),
                text(row, "requester"),
                row.get("approver") == null ? null : row.get("approver").toString(),
                ApprovalState.valueOf(text(row, "state")),
                row.get("decided_reason") == null ? "" : row.get("decided_reason").toString(),
                Boolean.TRUE.equals(row.get("self_approved")),
                instant(row, "created_at"),
                row.get("decided_at") == null ? null : instant(row, "decided_at"),
                instant(row, "expires_at"));
    }

    /** pgjdbc 对 timestamptz 可能给出 Timestamp 或 OffsetDateTime，两种都要能读。 */
    private static Instant instant(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value instanceof Timestamp timestamp) return timestamp.toInstant();
        if (value instanceof OffsetDateTime offset) return offset.toInstant();
        if (value instanceof Instant instant) return instant;
        throw new IllegalStateException("审批列 " + column + " 不是时间: " + value);
    }

    private static String text(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value == null) throw new IllegalStateException("审批行缺少列 " + column);
        return value.toString();
    }
}
