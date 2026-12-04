package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSpec;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 基于 {@link SharedQuotaMapper} 的实现；行→领域对象的转换集中在这里。 */
public final class SharedQuotaJdbcStore implements SharedQuotaStore {
    private final SharedQuotaMapper mapper;

    public SharedQuotaJdbcStore(SharedQuotaMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public long publish(SharedQuotaSpec spec) {
        return mapper.upsert(UUID.randomUUID(), spec.ref().environment(), spec.ref().domain(),
                spec.ref().quotaId(), spec.permits(), spec.periodMicros(), spec.burst(), spec.tag());
    }

    @Override
    public List<Pending> pending(int limit) {
        List<Pending> rows = new ArrayList<>();
        for (Map<String, Object> row : mapper.pending(limit)) {
            rows.add(toPending(row));
        }
        return rows;
    }

    @Override
    public boolean markProjected(UUID id, long epoch) {
        return mapper.advance(id, epoch) > 0;
    }

    @Override
    public void markReason(UUID id, String reason) {
        mapper.reason(id, reason);
    }

    @Override
    public Optional<Pending> find(SharedQuotaRef ref) {
        Map<String, Object> row = mapper.find(ref.environment(), ref.domain(), ref.quotaId());
        return row == null ? Optional.empty() : Optional.of(toPending(row));
    }

    private static Pending toPending(Map<String, Object> row) {
        SharedQuotaRef ref = new SharedQuotaRef(text(row, "environment"), text(row, "domain"), text(row, "quota_id"));
        SharedQuotaSpec spec = new SharedQuotaSpec(ref, number(row, "permits"), number(row, "period_micros"),
                (int) number(row, "burst"), text(row, "tag"));
        return new Pending((UUID) row.get("id"), spec, number(row, "epoch"), number(row, "projected_epoch"));
    }

    private static String text(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value == null) throw new IllegalStateException("共享配额行缺少列 " + column);
        return value.toString();
    }

    private static long number(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (!(value instanceof Number number)) {
            throw new IllegalStateException("共享配额列 " + column + " 不是数值: " + value);
        }
        return number.longValue();
    }
}
