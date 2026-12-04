package com.yakim.middleware.resilio.rule.nacos;

import com.yakim.middleware.resilio.core.*;
import com.yakim.middleware.resilio.rule.protocol.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class SignedPolicyRuntimeTest {
    private final RuleDocument.Scope scope = new RuleDocument.Scope("local", "integration", "demo-local");
    private final KeyPair keys;
    @TempDir
    Path temp;

    SignedPolicyRuntimeTest() throws Exception {
        keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static final String RESOURCE = "demo.request";

    private RuleDocument policy(int concurrency) {
        return new RuleDocument(List.of(new RuleDocument.Resource(RESOURCE, "p", "LOCAL", concurrency,
                List.of(new RuleDocument.Rate("r", 1, 1_000_000_000, 1)), null)));
    }

    private RuleDocument multi(String... resources) {
        return new RuleDocument(java.util.Arrays.stream(resources)
                .map(key -> new RuleDocument.Resource(key, "p", "LOCAL", 2,
                        List.of(new RuleDocument.Rate("r", 1, 1_000_000_000, 1)), null))
                .toList());
    }

    private String signed(long revision, RuleDocument document) {
        return RuleCodec.write(RuleCodec.sign(scope, revision, document, "key", keys.getPrivate()));
    }

    private String wire(long revision, int concurrency) {
        return RuleCodec.write(RuleCodec.sign(scope, revision, policy(concurrency), "key", keys.getPrivate()));
    }

    private SignedPolicyRuntime runtime(Path path, long minimum, AtomicLong clock) {
        return new SignedPolicyRuntime(scope, Map.of("key", keys.getPublic()), path, minimum, clock::get);
    }

    @Test
    void duplicateDeliveryCannotClearDebtAndPlatformRevisionMapsToLocalRevision() {
        var runtime = runtime(temp.resolve("last-good"), 0, new AtomicLong());
        String first = wire(100, 2);
        assertEquals("APPLIED", runtime.apply(first).result());
        var lease = assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire(RESOURCE)).lease();
        lease.close();
        for (int i = 0; i < 20; i++) assertEquals(0, runtime.apply(first).localRevision());
        assertInstanceOf(Admission.Rejected.class, runtime.tryAcquire(RESOURCE));
        assertEquals(1, runtime.apply(wire(200, 1)).localRevision());
        assertEquals(200, runtime.view().revision());
        assertInstanceOf(Admission.Rejected.class, runtime.tryAcquire(RESOURCE));
    }

    @Test
    void staleAndConflictingVersionsPreserveLastGoodAndRollbackMovesForward() {
        var runtime = runtime(temp.resolve("last-good"), 0, new AtomicLong());
        String first = wire(1, 2);
        runtime.apply(first);
        runtime.apply(wire(2, 1));
        assertEquals("STALE_REVISION", runtime.apply(first).reason());
        assertEquals("REVISION_CONFLICT", runtime.apply(wire(2, 2)).reason());
        assertEquals(2, runtime.view().revision());
        assertEquals("APPLIED", runtime.apply(wire(3, 2)).result());
        assertEquals(2, runtime.view().localRevision());
    }

    @Test
    void tamperingAndUnsupportedIdentityDoNotReplaceActiveGuard() {
        var runtime = runtime(temp.resolve("last-good"), 0, new AtomicLong());
        runtime.apply(wire(1, 2));
        assertEquals("INVALID_SIGNATURE", runtime.apply(wire(2, 2).replace("\"revision\":2", "\"revision\":3")).reason());
        // 同一资源内改 policyId 仍是身份迁移，必须拒绝；换资源键属于删旧增新，由快照层处理。
        var renamed = new RuleDocument(List.of(new RuleDocument.Resource(RESOURCE, "another-policy", "LOCAL", 2,
                List.of(new RuleDocument.Rate("r", 1, 1_000_000_000, 1)), null)));
        assertEquals("UNSUPPORTED_CHANGE", runtime.apply(signed(2, renamed)).reason());
        assertEquals(1, runtime.view().revision());
        assertEquals(0, runtime.view().localRevision());
        assertEquals(Set.of(RESOURCE), runtime.resourceKeys());
    }

    @Test
    void startupNeedsValidMinimumVersionAndRestoresSignedCacheWithoutControlPlane() throws Exception {
        var cache = temp.resolve("last-good");
        var clock = new AtomicLong();
        var original = runtime(cache, 2, clock);
        assertFalse(original.view().ready());
        assertThrows(IllegalStateException.class, () -> original.tryAcquire(RESOURCE));
        assertEquals("STALE_REVISION", original.apply(wire(1, 2)).reason());
        original.apply(wire(2, 2));
        assertTrue(original.view().ready());
        var restored = runtime(cache, 2, clock);
        restored.restore(null);
        assertTrue(restored.view().ready());
        assertEquals(2, restored.view().revision());
        var tooOld = runtime(cache, 3, clock);
        tooOld.restore(null);
        assertFalse(tooOld.view().ready());
        Files.writeString(cache, "invalid");
        var bad = runtime(cache, 0, clock);
        bad.restore(null);
        assertFalse(bad.view().ready());
    }

    @Test
    void writeFailureNeverRollsBackOrReappliesSuccessfulCoreUpdate() throws Exception {
        var blocker = temp.resolve("parent");
        Files.writeString(blocker, "not-a-directory");
        var runtime = runtime(blocker.resolve("last-good"), 0, new AtomicLong());
        assertEquals("PERSISTENCE_FAILED", runtime.apply(wire(1, 2)).reason());
        assertTrue(runtime.view().ready());
        assertEquals(0, runtime.view().localRevision());
        assertEquals("PERSISTENCE_FAILED", runtime.retryApplied().reason());
        assertEquals(0, runtime.view().localRevision());
        assertEquals("PERSISTENCE_FAILED", runtime.apply(wire(2, 1)).reason());
        assertEquals(1, runtime.view().localRevision());
        runtime.apply(wire(2, 1));
        assertEquals(1, runtime.view().localRevision());
    }

    @Test
    void multiResourceSnapshotAppliesAllResourcesInOneRevision() {
        var runtime = runtime(temp.resolve("last-good"), 0, new AtomicLong());
        assertEquals("APPLIED", runtime.apply(signed(5, multi("a.first", "b.second", "c.third"))).result());
        assertEquals(3, runtime.view().resourceCount());
        assertEquals(Set.of("a.first", "b.second", "c.third"), runtime.resourceKeys());
        assertEquals(0, runtime.view().localRevision());
        for (String key : runtime.resourceKeys()) {
            assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire(key));
        }
        assertThrows(IllegalStateException.class, () -> runtime.tryAcquire("d.unknown"));
    }

    @Test
    void oneResourceOverflowRejectsWholeSnapshotAndKeepsBothUntouched() {
        var runtime = runtime(temp.resolve("last-good"), 0, new AtomicLong());
        var initial = new RuleDocument(List.of(
                new RuleDocument.Resource("a.first", "p", "LOCAL", 2, List.of(), null),
                new RuleDocument.Resource("b.second", "p", "LOCAL", 2,
                        List.of(new RuleDocument.Rate("r", 1, 1, 4)), null)));
        assertEquals("APPLIED", runtime.apply(signed(1, initial)).result());
        for (int i = 0; i < 4; i++) {
            assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire("b.second")).lease().close();
        }
        var overflow = new RuleDocument(List.of(
                new RuleDocument.Resource("a.first", "p", "LOCAL", 3, List.of(), null),
                new RuleDocument.Resource("b.second", "p", "LOCAL", 2,
                        List.of(new RuleDocument.Rate("r", 1, Long.MAX_VALUE / 8, 1)), null)));
        var result = runtime.apply(signed(2, overflow));
        assertEquals("REJECTED", result.result());
        assertEquals("DEBT_OVERFLOW", result.reason());
        assertEquals(1, runtime.view().revision());
        // a.first 的并发上限仍为旧值 2：第三次准入被拒。
        var first = assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire("a.first")).lease();
        var second = assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire("a.first")).lease();
        assertEquals(Admission.Reason.CONCURRENCY_LIMITED,
                assertInstanceOf(Admission.Rejected.class, runtime.tryAcquire("a.first")).reason());
        first.close();
        second.close();
        // b.second 仍是旧规则，第五次被速率规则拒绝。
        assertEquals(Admission.Reason.RATE_LIMITED,
                assertInstanceOf(Admission.Rejected.class, runtime.tryAcquire("b.second")).reason());
    }

    @Test
    void removedResourceStopsServingButInFlightLeaseStillCompletes() {
        var runtime = runtime(temp.resolve("last-good"), 0, new AtomicLong());
        assertEquals("APPLIED", runtime.apply(signed(1, multi("a.first", "b.second"))).result());
        var inFlight = assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire("a.first")).lease();
        assertEquals("APPLIED", runtime.apply(signed(2, multi("b.second"))).result());
        assertEquals(Set.of("b.second"), runtime.resourceKeys());
        assertThrows(IllegalStateException.class, () -> runtime.tryAcquire("a.first"));
        // 已持有的 Lease 指向旧 Guard，仍能正常完成，不会泄漏或重复释放。
        assertTrue(inFlight.complete(Outcome.SUCCESS));
        assertFalse(inFlight.complete(Outcome.FAILURE));
        assertEquals("APPLIED", runtime.apply(signed(3, multi("a.first", "b.second"))).result());
        assertEquals(Set.of("a.first", "b.second"), runtime.resourceKeys());
        assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire("a.first"));
    }

    @Test
    void concurrentOutOfOrderDeliveryNeverRegressesAcceptedRevision() throws Exception {
        var runtime = runtime(temp.resolve("last-good"), 0, new AtomicLong());
        runtime.apply(wire(0, 2));
        var pool = Executors.newFixedThreadPool(8);
        var pending = new ArrayList<Future<?>>();
        try {
            for (int i = 1; i <= 50; i++) {
                String message = wire(i, 2);
                pending.add(pool.submit(() -> runtime.apply(message)));
            }
            for (var future : pending) future.get(10, TimeUnit.SECONDS);
            assertEquals(50, runtime.view().revision());
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
