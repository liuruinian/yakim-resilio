package com.yakim.middleware.resilio.testkit;

import com.yakim.middleware.resilio.core.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.yakim.middleware.resilio.core.CircuitStatus.State.*;
import static com.yakim.middleware.resilio.core.PolicyUpdate.Status.*;
import static com.yakim.middleware.resilio.testkit.CircuitBreakerTest.*;
import static com.yakim.middleware.resilio.testkit.LocalGovernanceTest.*;
import static org.junit.jupiter.api.Assertions.*;

class PolicyUpdateTest {
    private static LocalPolicy ratePolicy(long interval, int burst, int concurrency) {
        return new LocalPolicy("route", "policy", concurrency,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1, ns(interval), burst))));
    }

    private static long waitNanos(LocalGuard guard) {
        var rejection = assertInstanceOf(Admission.Rejected.class, guard.tryAcquire());
        assertEquals(Admission.Reason.RATE_LIMITED, rejection.reason());
        return rejection.retryAfterNanos();
    }

    @Test
    void snapshotsAreImmutableAndOldLeaseKeepsItsVersion() {
        var guard = new LocalGuard(ratePolicy(10, 3, 3), new ManualClock(0));
        var old = lease(guard);
        var initial = guard.snapshot();
        var next = ratePolicy(20, 3, 2);
        assertEquals(APPLIED, guard.update(0, next).status());
        assertEquals(1, guard.snapshot().revision());
        assertSame(next, guard.policy());
        assertSame(initial, old.snapshot());
        assertEquals(3, old.snapshot().policy().maxConcurrentCalls());
        old.close();
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void concurrencyReductionKeepsRealOccupancy() {
        var guard = new LocalGuard(new LocalPolicy("route", "policy", 3, List.of()), new ManualClock(0));
        var a = lease(guard);
        var b = lease(guard);
        var c = lease(guard);
        assertTrue(guard.update(0, new LocalPolicy("route", "policy", 1, List.of())).applied());
        assertEquals(3, guard.activeCalls());
        a.close();
        b.close();
        assertEquals(Admission.Reason.CONCURRENCY_LIMITED,
                assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).reason());
        c.close();
        lease(guard).close();
        assertEquals(0, guard.activeCalls());
    }

    @ParameterizedTest
    @ValueSource(longs = {5, 10, 20})
    void changingRateOrShrinkingBurstNeverErasesDebt(long nextInterval) {
        var clock = new ManualClock(0);
        var guard = new LocalGuard(ratePolicy(10, 3, 1), clock);
        for (int i = 0; i < 3; i++) lease(guard).close();
        assertTrue(guard.update(0, ratePolicy(nextInterval, 1, 1)).applied());
        long expected = Math.max(30, 3 * nextInterval);
        assertEquals(expected, waitNanos(guard));
        clock.advance(ns(expected - 1));
        assertEquals(1, waitNanos(guard));
        clock.advance(ns(1));
        lease(guard).close();
        assertEquals(nextInterval, waitNanos(guard));
    }

    @Test
    void fractionalDebtConversionRoundsUp() {
        var clock = new ManualClock(0);
        var guard = new LocalGuard(ratePolicy(3, 2, 1), clock);
        lease(guard).close();
        lease(guard).close();
        clock.advance(ns(1));
        assertTrue(guard.update(0, ratePolicy(4, 1, 1)).applied());
        assertEquals(7, waitNanos(guard));
    }

    @Test
    void increasingBurstAddsOnlyExplicitCapacity() {
        var guard = new LocalGuard(ratePolicy(10, 3, 1), new ManualClock(0));
        for (int i = 0; i < 3; i++) lease(guard).close();
        assertTrue(guard.update(0, ratePolicy(10, 4, 1)).applied());
        lease(guard).close();
        assertEquals(10, waitNanos(guard));
    }

    @Test
    void identicalRepeatedUpdatesCannotRefillBucket() {
        var p = ratePolicy(10, 1, 1);
        var guard = new LocalGuard(p, new ManualClock(0));
        lease(guard).close();
        for (long i = 0; i < 100; i++) {
            assertTrue(guard.update(i, p).applied());
            assertEquals(10, waitNanos(guard));
        }
    }

    @Test
    void oscillatingRatesRejectExcessiveConservativeDebtWithoutPartialUpdate() {
        var guard = new LocalGuard(ratePolicy(1, 1, 1), new ManualClock(0));
        lease(guard).close();
        for (long i = 0; i < 256; i++) {
            var before = guard.snapshot();
            long wait = waitNanos(guard);
            var update = guard.update(i, ratePolicy(i % 2 == 0 ? 2 : 1, 1, 1));
            if (!update.applied()) {
                assertEquals(DEBT_OVERFLOW, update.status());
                assertSame(before, guard.snapshot());
                assertEquals(wait, waitNanos(guard));
                return;
            }
        }
        fail("反复切换速率形成过大保守债务时必须明确拒绝更新");
    }

    @Test
    void updateArithmeticHandlesLargeIntermediateProducts() {
        var guard = new LocalGuard(ratePolicy(1_000_000_000, 2, 1), new ManualClock(0));
        lease(guard).close();
        lease(guard).close();
        assertTrue(guard.update(0, ratePolicy(5_000_000_000L, 1, 1)).applied());
        assertEquals(10_000_000_000L, waitNanos(guard));
    }

    @Test
    void lastRuleConversionFailureDoesNotPartiallyApplyAnyState() {
        var clock = new ManualClock(0);
        var p = new LocalPolicy("route", "policy", 2, List.of(
                new LocalPolicy.RateRule("first", new RateLimit(1, ns(1), 2)),
                new LocalPolicy.RateRule("last", new RateLimit(1, ns(1), 2))), count(4, 4, 5_000, 1));
        var guard = new LocalGuard(p, clock, () -> 0);
        var control = new LocalGuard(p, clock, () -> 0);
        for (int i = 0; i < 2; i++) {
            lease(guard).complete(Outcome.SUCCESS);
            lease(control).complete(Outcome.SUCCESS);
        }
        var before = guard.snapshot();
        var status = guard.circuitStatus();
        var next = new LocalPolicy("route", "policy", 1, List.of(
                new LocalPolicy.RateRule("first", new RateLimit(1, ns(10), 1)),
                new LocalPolicy.RateRule("last", new RateLimit(1, ns(Long.MAX_VALUE / 4), 1))), count(2, 2, 10_000, 2));
        assertEquals(DEBT_OVERFLOW, guard.update(0, next).status());
        assertSame(before, guard.snapshot());
        assertEquals(status, guard.circuitStatus());
        for (int i = 0; i < 10; i++) {
            Admission actual = guard.tryAcquire();
            Admission expected = control.tryAcquire();
            if (actual instanceof Admission.Allowed allowed) {
                var other = assertInstanceOf(Admission.Allowed.class, expected);
                assertEquals(2, allowed.lease().snapshot().policy().maxConcurrentCalls());
                allowed.lease().close();
                other.lease().close();
            } else {
                assertEquals(expected, actual);
            }
            clock.advance(ns(1));
        }
    }

    @Test
    void rejectsResourceKeyPolicyIdAndCircuitToggling() {
        var p = ratePolicy(10, 1, 1);
        var guard = new LocalGuard(p, new ManualClock(0));
        var initial = guard.snapshot();
        var candidates = List.of(
                new LocalPolicy("other", "policy", 1, p.rateRules()),
                new LocalPolicy("route", "other", 1, p.rateRules()),
                new LocalPolicy("route", "policy", 1, p.rateRules(), count(1, 1, 10_000, 1)));
        for (LocalPolicy next : candidates) {
            assertEquals(UNSUPPORTED_CHANGE, guard.update(0, next).status());
            assertSame(initial, guard.snapshot());
        }
        var enabled = guard(count(1, 1, 10_000, 1), new ManualClock(0));
        assertEquals(UNSUPPORTED_CHANGE, enabled.update(0, new LocalPolicy("route", "policy", 16, List.of())).status());
    }

    @Test
    void rateRulesMayBeAddedRemovedAndReordered() {
        var clock = new ManualClock(0);
        var guard = new LocalGuard(new LocalPolicy("route", "policy", 4, List.of()), clock);
        // 无速率规则时可连续准入。
        lease(guard).close();
        lease(guard).close();
        var single = new LocalPolicy("route", "policy", 4,
                List.of(new LocalPolicy.RateRule("r", new RateLimit(1, ns(10), 1))));
        assertEquals(APPLIED, guard.update(0, single).status());
        lease(guard).close();
        // 新增规则满桶起步，用完即受限制。
        assertEquals(10, waitNanos(guard));
        var reordered = new LocalPolicy("route", "policy", 4, List.of(
                new LocalPolicy.RateRule("s", new RateLimit(1, ns(5), 1)),
                new LocalPolicy.RateRule("r", new RateLimit(1, ns(10), 1))));
        assertEquals(APPLIED, guard.update(1, reordered).status());
        var rejection = assertInstanceOf(Admission.Rejected.class, guard.tryAcquire());
        // 按 policyId 匹配：r 的债务被保留并命中拒绝；s 是新规则，本次满桶起步并被消耗。
        assertEquals("r", rejection.policyId());
        // 删除全部规则后不再受速率限制。
        assertEquals(APPLIED, guard.update(2, new LocalPolicy("route", "policy", 4, List.of())).status());
        lease(guard).close();
        lease(guard).close();
    }

    @Test
    void stagingDoesNotChangeStateUntilCommit() {
        var guard = new LocalGuard(ratePolicy(10, 1, 1), new ManualClock(0));
        lease(guard).close();
        var stage = guard.stage(0, ratePolicy(10, 2, 1));
        assertInstanceOf(LocalGuard.Stage.Ready.class, stage);
        assertEquals(0, guard.snapshot().revision());
        assertEquals(1, guard.policy().rateRules().get(0).limit().burst());
        assertInstanceOf(Admission.Rejected.class, guard.tryAcquire());
        var staged = ((LocalGuard.Stage.Ready) stage).staged();
        assertEquals(1, guard.commit(staged));
        assertEquals(1, guard.snapshot().revision());
        assertEquals(2, guard.policy().rateRules().get(0).limit().burst());
        lease(guard).close();
    }

    @Test
    void commitAllAppliesEveryGuardAndReportsRevisions() {
        var a = new LocalGuard(new LocalPolicy("a", "p", 1, List.of()), new ManualClock(0));
        var b = new LocalGuard(new LocalPolicy("b", "p", 1, List.of()), new ManualClock(0));
        var sa = ((LocalGuard.Stage.Ready) a.stage(0, new LocalPolicy("a", "p", 2, List.of()))).staged();
        var sb = ((LocalGuard.Stage.Ready) b.stage(0, new LocalPolicy("b", "p", 3, List.of()))).staged();
        var revisions = LocalGuard.commitAll(List.of(sa, sb));
        assertEquals(1L, revisions.get("a"));
        assertEquals(1L, revisions.get("b"));
        assertEquals(2, a.policy().maxConcurrentCalls());
        assertEquals(3, b.policy().maxConcurrentCalls());
    }

    @Test
    void commitAllRejectsDuplicateTokensAndStaleStages() {
        var a = new LocalGuard(new LocalPolicy("a", "p", 1, List.of()), new ManualClock(0));
        var token = ((LocalGuard.Stage.Ready) a.stage(0, new LocalPolicy("a", "p", 2, List.of()))).staged();
        assertThrows(IllegalArgumentException.class, () -> LocalGuard.commitAll(List.of(token, token)));
        assertEquals(0, a.snapshot().revision());
        assertTrue(a.update(0, new LocalPolicy("a", "p", 5, List.of())).applied());
        assertThrows(IllegalStateException.class, () -> a.commit(token));
        assertEquals(1, a.snapshot().revision());
        assertEquals(5, a.policy().maxConcurrentCalls());
    }

    @Test
    void competingExpectedRevisionHasExactlyOneWinner() throws Exception {
        var p = ratePolicy(10, 1, 1);
        var guard = new LocalGuard(p, new ManualClock(0));
        var winners = new AtomicInteger();
        race(32, () -> {
            var update = guard.update(0, p);
            if (update.applied()) winners.incrementAndGet();
            else assertEquals(REVISION_CONFLICT, update.status());
        });
        assertEquals(1, winners.get());
        assertEquals(1, guard.snapshot().revision());
    }

    @Test
    void closedStructuralUpdateDiscardsOnlyOldStatistics() {
        var clock = new ManualClock(0);
        var guard = guard(count(4, 4, 10_000, 1), clock);
        lease(guard).complete(Outcome.FAILURE);
        var old = lease(guard);
        assertTrue(guard.update(0, policy(count(2, 2, 10_000, 1))).applied());
        old.complete(Outcome.FAILURE);
        assertEquals(0, guard.circuitStatus().calls());
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(1, guard.circuitStatus().calls());
        assertEquals(CLOSED, guard.circuitStatus().state());
    }

    @Test
    void rateOnlyUpdateDoesNotDiscardCircuitResults() {
        var circuit = count(1, 1, 10_000, 1);
        var guard = guard(circuit, new ManualClock(0));
        var old = lease(guard);
        assertTrue(guard.update(0, new LocalPolicy("route", "policy", 8, List.of(), circuit)).applied());
        old.complete(Outcome.FAILURE);
        assertEquals(OPEN, guard.circuitStatus().state());
    }

    @Test
    void openUpdatePreservesCurrentDeadlineAndProtection() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 1), clock);
        lease(guard).complete(Outcome.FAILURE);
        var next = new CircuitPolicy(CircuitPolicy.WindowType.TIME, 3, ns(10),
                2, 5_000, 10_000, ns(50), ns(1_000), Duration.ZERO, 2, ns(100));
        clock.advance(ns(5));
        assertTrue(guard.update(0, policy(next)).applied());
        assertEquals(OPEN, guard.circuitStatus().state());
        assertEquals(5, assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).retryAfterNanos());
        clock.advance(ns(5));
        var first = lease(guard);
        var second = lease(guard);
        first.complete(Outcome.FAILURE);
        second.close();
        assertEquals(1_000, assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).retryAfterNanos());
    }

    @Test
    void halfOpenReconfigurationPreservesCrossGenerationOccupancy() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 2), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        var a = lease(guard);
        var b = lease(guard);
        for (int i = 0; i < 4; i++) {
            assertTrue(guard.update(i, policy(count(i + 2, 1, 10_000, 1))).applied());
            assertEquals(HALF_OPEN, guard.circuitStatus().state());
            assertEquals(2, guard.circuitStatus().activeProbes());
            rejectCircuit(guard);
        }
        a.complete(Outcome.SUCCESS);
        rejectCircuit(guard);
        b.complete(Outcome.FAILURE);
        assertEquals(HALF_OPEN, guard.circuitStatus().state());
        assertEquals(0, guard.circuitStatus().successfulProbes());
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void halfOpenUpdatesCannotExtendResidenceDeadline() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 1), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        var probe = lease(guard);
        clock.advance(ns(90));
        var next = new CircuitPolicy(CircuitPolicy.WindowType.COUNT, 2, Duration.ZERO,
                1, 10_000, 10_000, ns(50), ns(10), Duration.ZERO, 1, ns(10_000));
        assertTrue(guard.update(0, policy(next)).applied());
        clock.advance(ns(10));
        rejectCircuit(guard);
        assertEquals(OPEN, guard.circuitStatus().state());
        assertEquals(1, guard.circuitStatus().activeProbes());
        probe.close();
        assertEquals(0, guard.circuitStatus().activeProbes());
    }

    @Test
    void updateClockFailureLeavesAllStateUntouched() {
        var fail = new AtomicBoolean();
        var p = ratePolicy(10, 1, 1);
        var guard = new LocalGuard(p, () -> {
            if (fail.get()) throw new IllegalStateException("更新时钟故障");
            return 0;
        });
        lease(guard).close();
        var before = guard.snapshot();
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> guard.update(0, ratePolicy(20, 1, 2)));
        assertSame(before, guard.snapshot());
        fail.set(false);
        assertEquals(10, waitNanos(guard));
    }

    @Test
    void admissionCompletionAndUpdatesObserveOnlyWholeVersions() throws Exception {
        var clock = new ManualClock(0);
        var guard = new LocalGuard(ratePolicy(1, 10_000, 4), clock);
        var tasks = new AtomicInteger();
        race(16, () -> {
            if (tasks.getAndIncrement() == 0) {
                for (long i = 0; i < 500; i++) {
                    assertTrue(guard.update(i, ratePolicy(i + 1, 10_000, (int) (i % 2 + 4))).applied());
                }
            } else {
                for (int i = 0; i < 500; i++) {
                    if (guard.tryAcquire() instanceof Admission.Allowed allowed) {
                        try (var call = allowed.lease()) {
                            var snap = call.snapshot();
                            if (snap.revision() > 0) {
                                long parity = (snap.revision() - 1) % 2;
                                assertEquals(snap.revision(), snap.policy().rateRules().get(0).limit().intervalNanos());
                                assertEquals(parity + 4, snap.policy().maxConcurrentCalls());
                            }
                        }
                    }
                }
            }
        });
        assertEquals(500, guard.snapshot().revision());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void blockedExternalClockCannotHoldResourceBarrierAndLateSamplesCannotRegressTime() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var block = new AtomicBoolean();
        var clock = new ManualClock(0);
        var guard = new LocalGuard(ratePolicy(10, 1, 2), () -> {
            long sample = clock.nanoTime();
            if (block.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("未释放测试时钟");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
            }
            return sample;
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            block.set(true);
            var delayed = executor.submit(guard::tryAcquire);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            clock.advance(ns(100));
            var update = executor.submit(() -> guard.update(0, ratePolicy(10, 1, 2)));
            assertTrue(update.get(5, TimeUnit.SECONDS).applied());
            lease(guard).close();
            release.countDown();
            var rejected = assertInstanceOf(Admission.Rejected.class, delayed.get(5, TimeUnit.SECONDS));
            assertEquals(10, rejected.retryAfterNanos());
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
