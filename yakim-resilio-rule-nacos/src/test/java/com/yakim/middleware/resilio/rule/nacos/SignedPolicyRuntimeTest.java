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

    private RuleDocument policy(int concurrency) {
        return new RuleDocument(List.of(new RuleDocument.Resource("demo.request", "p", "LOCAL", concurrency,
                List.of(new RuleDocument.Rate("r", 1, 1_000_000_000, 1)), null)));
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
        var lease = assertInstanceOf(Admission.Allowed.class, runtime.tryAcquire()).lease();
        lease.close();
        for (int i = 0; i < 20; i++) assertEquals(0, runtime.apply(first).localRevision());
        assertInstanceOf(Admission.Rejected.class, runtime.tryAcquire());
        assertEquals(1, runtime.apply(wire(200, 1)).localRevision());
        assertEquals(200, runtime.view().revision());
        assertInstanceOf(Admission.Rejected.class, runtime.tryAcquire());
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
        var other = new RuleDocument(List.of(new RuleDocument.Resource("other.resource", "p", "LOCAL", 2,
                List.of(new RuleDocument.Rate("r", 1, 1_000_000_000, 1)), null)));
        String changed = RuleCodec.write(RuleCodec.sign(scope, 2, other, "key", keys.getPrivate()));
        assertEquals("UNSUPPORTED_CHANGE", runtime.apply(changed).reason());
        assertEquals(1, runtime.view().revision());
        assertEquals(0, runtime.view().localRevision());
    }

    @Test
    void startupNeedsValidMinimumVersionAndRestoresSignedCacheWithoutControlPlane() throws Exception {
        var cache = temp.resolve("last-good");
        var clock = new AtomicLong();
        var original = runtime(cache, 2, clock);
        assertFalse(original.view().ready());
        assertThrows(IllegalStateException.class, original::tryAcquire);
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
