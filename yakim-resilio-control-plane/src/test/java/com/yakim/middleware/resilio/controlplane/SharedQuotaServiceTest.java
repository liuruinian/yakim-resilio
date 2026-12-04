package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.controlplane.app.SharedQuotaService;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSink;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSpec;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** 投影语义不依赖 PG 与 Redis：两个端口都用假实现，验证「哪些结果才推进进度」。 */
class SharedQuotaServiceTest {
    private static final SharedQuotaRef REF = new SharedQuotaRef("prod", "login", "sms-code");

    @Test
    void publishReportsTheEpochAssignedByStorageNotByCaller() {
        FakeStore store = new FakeStore();
        SharedQuotaService service = new SharedQuotaService(store, (spec, epoch, expected) -> SharedQuotaSink.Result.APPLIED);

        assertEquals(7L, service.publish(spec()).get("epoch"));
        assertEquals(8L, service.publish(spec()).get("epoch"), "每次发布都必须拿到更大的 epoch");
        assertEquals("PENDING", service.publish(spec()).get("projection"));
    }

    @Test
    void invalidParametersAreRejectedBeforeTouchingStorage() {
        FakeStore store = new FakeStore();
        SharedQuotaService service = new SharedQuotaService(store, (spec, epoch, expected) -> SharedQuotaSink.Result.APPLIED);

        // 每秒 0 次
        assertThrows(IllegalArgumentException.class,
                () -> service.publish(new SharedQuotaSpec(REF, 0, 1_000_000, 1, "gcra")));
        assertTrue(store.published.isEmpty(), "参数非法时不应写入存储");
    }

    @Test
    void appliedAndStaleAdvanceTheProjectionCursor() {
        FakeStore store = new FakeStore();
        store.pending.add(row(1, 1, 0));
        store.pending.add(row(2, 5, 3));
        SharedQuotaService service = new SharedQuotaService(store, new SequencedSink(
                SharedQuotaSink.Result.APPLIED, SharedQuotaSink.Result.STALE));

        Map<String, Object> summary = service.project(10);

        assertEquals(1, summary.get("applied"));
        assertEquals(1, summary.get("stale"));
        assertEquals(List.of("1->1", "2->5"), store.advanced, "STALE 表示 Redis 已有目标版本，应视为已完成");
    }

    @Test
    void conflictAndUnavailableDoNotAdvanceSoTheRowIsRetried() {
        FakeStore store = new FakeStore();
        store.pending.add(row(1, 2, 1));
        store.pending.add(row(2, 2, 1));
        SharedQuotaService service = new SharedQuotaService(store, new SequencedSink(
                SharedQuotaSink.Result.CONFLICT, SharedQuotaSink.Result.UNAVAILABLE));

        Map<String, Object> summary = service.project(10);

        assertEquals(1, summary.get("conflict"));
        assertEquals(1, summary.get("unavailable"));
        assertTrue(store.advanced.isEmpty(), "投影失败绝不能把进度写成功");
        assertEquals(Map.of(UUID.fromString("00000000-0000-0000-0000-000000000001"), "CONFLICT",
                UUID.fromString("00000000-0000-0000-0000-000000000002"), "UNAVAILABLE"), store.reasons);
    }

    @Test
    void projectionIsBoundedAndIdempotentWhenNothingIsPending() {
        FakeStore store = new FakeStore();
        SharedQuotaService service = new SharedQuotaService(store,
                (spec, epoch, expected) -> SharedQuotaSink.Result.APPLIED);

        assertEquals(0, service.project(10).get("applied"));
        assertTrue(store.advanced.isEmpty());
    }

    private static SharedQuotaSpec spec() {
        return new SharedQuotaSpec(REF, 5, 1_000_000, 3, "gcra");
    }

    private static SharedQuotaStore.Pending row(int index, long epoch, long projected) {
        SharedQuotaRef ref = new SharedQuotaRef("prod", "login", "q" + index);
        return new SharedQuotaStore.Pending(
                UUID.fromString(String.format("00000000-0000-0000-0000-%012d", index)),
                new SharedQuotaSpec(ref, 5, 1_000_000, 3, "gcra"), epoch, projected);
    }

    /** 按顺序返回预设结果，用完后一律 APPLIED。 */
    private static final class SequencedSink implements SharedQuotaSink {
        private final SharedQuotaSink.Result[] results;
        private int cursor;

        private SequencedSink(SharedQuotaSink.Result... results) {
            this.results = results;
        }

        @Override
        public Result apply(SharedQuotaSpec spec, long epoch, long expectedEpoch) {
            return cursor < results.length ? results[cursor++] : Result.APPLIED;
        }
    }

    private static final class FakeStore implements SharedQuotaStore {
        private long epoch = 6;
        private final List<SharedQuotaSpec> published = new ArrayList<>();
        private final List<SharedQuotaStore.Pending> pending = new ArrayList<>();
        private final List<String> advanced = new ArrayList<>();
        private final Map<UUID, String> reasons = new java.util.LinkedHashMap<>();

        @Override
        public long publish(SharedQuotaSpec spec) {
            published.add(spec);
            return ++epoch;
        }

        @Override
        public List<SharedQuotaStore.Pending> pending(int limit) {
            return pending.subList(0, Math.min(limit, pending.size()));
        }

        @Override
        public boolean markProjected(UUID id, long target) {
            advanced.add(indexOf(id) + "->" + target);
            return true;
        }

        @Override
        public void markReason(UUID id, String reason) {
            reasons.put(id, reason);
        }

        @Override
        public Optional<SharedQuotaStore.Pending> find(SharedQuotaRef ref) {
            return pending.stream().filter(row -> row.spec().ref().equals(ref)).findFirst();
        }

        private int indexOf(UUID id) {
            return Integer.parseInt(id.toString().substring(24));
        }
    }
}
