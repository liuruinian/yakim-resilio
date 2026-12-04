package com.yakim.middleware.resilio.testkit;

import com.yakim.middleware.resilio.core.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.yakim.middleware.resilio.core.CircuitStatus.State.*;
import static com.yakim.middleware.resilio.testkit.LocalGovernanceTest.*;
import static org.junit.jupiter.api.Assertions.*;

class CircuitBreakerTest {
    static Duration ns(long value) {
        return Duration.ofNanos(value);
    }

    static CircuitPolicy count(int size, int min, int failureBps, int probes) {
        return new CircuitPolicy(CircuitPolicy.WindowType.COUNT, size, Duration.ZERO,
                min, failureBps, 5_000, ns(50), ns(10), Duration.ZERO, probes, ns(100));
    }

    static LocalPolicy policy(CircuitPolicy circuit) {
        return new LocalPolicy("route", "policy", 16, List.of(), circuit);
    }

    static LocalGuard guard(CircuitPolicy circuit, NanoClock clock) {
        return new LocalGuard(policy(circuit), clock, () -> 0);
    }

    static void rejectCircuit(LocalGuard guard) {
        assertEquals(Admission.Reason.CIRCUIT_OPEN,
                assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).reason());
    }

    @Test
    void minimumSamplesAndExactFailureThreshold() {
        var guard = guard(count(4, 4, 5_000, 2), new ManualClock(0));
        lease(guard).complete(Outcome.FAILURE);
        lease(guard).complete(Outcome.SUCCESS);
        lease(guard).complete(Outcome.FAILURE);
        assertEquals(CLOSED, guard.circuitStatus().state());
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(OPEN, guard.circuitStatus().state());
        assertEquals(4, guard.circuitStatus().calls());
        assertEquals(2, guard.circuitStatus().failures());
        assertEquals(10, assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).retryAfterNanos());
    }

    @Test
    void countWindowEvictsOldResults() {
        var guard = guard(count(3, 3, 10_000, 1), new ManualClock(0));
        lease(guard).complete(Outcome.FAILURE);
        for (int i = 0; i < 3; i++) lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
        assertEquals(3, guard.circuitStatus().calls());
        assertEquals(0, guard.circuitStatus().failures());
    }

    @Test
    void slowBoundaryAndFailureAreIndependentNumerators() {
        var clock = new ManualClock(0);
        var guard = guard(count(4, 4, 10_000, 1), clock);
        for (int i = 0; i < 2; i++) lease(guard).complete(Outcome.SUCCESS);
        var slowFailure = lease(guard);
        clock.advance(ns(50));
        slowFailure.complete(Outcome.FAILURE);
        var slowSuccess = lease(guard);
        clock.advance(ns(50));
        slowSuccess.complete(Outcome.SUCCESS);
        assertEquals(4, guard.circuitStatus().calls());
        assertEquals(1, guard.circuitStatus().failures());
        assertEquals(2, guard.circuitStatus().slowCalls());
        assertEquals(OPEN, guard.circuitStatus().state());
    }

    @Test
    void cancellationAndUnknownNeverBecomeSamples() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 1), clock);
        var cancelled = lease(guard);
        clock.advance(ns(60));
        cancelled.complete(Outcome.CANCELLED);
        lease(guard).close();
        assertEquals(0, guard.circuitStatus().calls());
        assertEquals(CLOSED, guard.circuitStatus().state());
        assertEquals(0, guard.activeCalls());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -500, Long.MAX_VALUE - 5, Long.MIN_VALUE + 5})
    void openDeadlineAndHalfOpenRecoveryAcrossTimerWrap(long start) {
        var clock = new ManualClock(start);
        var guard = guard(count(1, 1, 10_000, 2), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(9));
        assertEquals(1, assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).retryAfterNanos());
        clock.advance(ns(1));
        var first = lease(guard);
        var second = lease(guard);
        rejectCircuit(guard);
        first.complete(Outcome.SUCCESS);
        rejectCircuit(guard);
        assertEquals(HALF_OPEN, guard.circuitStatus().state());
        second.complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
        assertEquals(0, guard.circuitStatus().calls());
        assertEquals(0, guard.circuitStatus().activeProbes());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 5, -1, Long.MIN_VALUE})
    void jitterUsesBoundedInjectedEntropy(long entropy) {
        var clock = new ManualClock(0);
        var p = new CircuitPolicy(CircuitPolicy.WindowType.COUNT, 1, Duration.ZERO,
                1, 10_000, 10_000, ns(50), ns(10), ns(5), 1, ns(100));
        var guard = new LocalGuard(policy(p), clock, () -> entropy);
        lease(guard).complete(Outcome.FAILURE);
        long wait = 10 + Math.floorMod(entropy, 6);
        assertEquals(wait, assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).retryAfterNanos());
        clock.advance(ns(wait));
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
    }

    @Test
    void oldClosedResultCannotReopenRecoveredGeneration() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 1), clock);
        var old = lease(guard);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        lease(guard).complete(Outcome.SUCCESS);
        old.complete(Outcome.FAILURE);
        assertEquals(CLOSED, guard.circuitStatus().state());
        assertEquals(0, guard.circuitStatus().calls());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void cancelledOrUnstartedProbeCanBeReplacedButNotCountedAsSuccess() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 1), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        lease(guard).complete(Outcome.CANCELLED);
        lease(guard).close();
        assertEquals(HALF_OPEN, guard.circuitStatus().state());
        assertEquals(0, guard.circuitStatus().successfulProbes());
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void halfOpenFailureOrSlowSuccessReopens(boolean failure) {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 2), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        var probe = lease(guard);
        if (!failure) clock.advance(ns(50));
        probe.complete(failure ? Outcome.FAILURE : Outcome.SUCCESS);
        assertEquals(OPEN, guard.circuitStatus().state());
        rejectCircuit(guard);
    }

    @Test
    void halfOpenTimeoutDoesNotFreeStillRunningProbe() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 1), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        var old = lease(guard);
        clock.advance(ns(100));
        rejectCircuit(guard);
        assertEquals(1, guard.circuitStatus().activeProbes());
        assertEquals(1, guard.activeCalls());
        clock.advance(ns(10));
        rejectCircuit(guard);
        assertEquals(HALF_OPEN, guard.circuitStatus().state());
        old.complete(Outcome.SUCCESS);
        assertEquals(0, guard.circuitStatus().successfulProbes());
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
    }

    @Test
    void completionAtHalfOpenDeadlineCannotCloseCircuit() {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 1), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        var probe = lease(guard);
        clock.advance(ns(100));
        probe.complete(Outcome.SUCCESS);
        assertEquals(OPEN, guard.circuitStatus().state());
        assertEquals(0, guard.activeCalls());
        assertEquals(0, guard.circuitStatus().activeProbes());
    }

    @Test
    void halfOpenCompetitionAndRepeatedCompletionCannotOverAdmit() throws Exception {
        var clock = new ManualClock(0);
        var guard = guard(count(1, 1, 10_000, 3), clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        var leases = new ConcurrentLinkedQueue<Lease>();
        race(32, () -> {
            if (guard.tryAcquire() instanceof Admission.Allowed allowed) leases.add(allowed.lease());
        });
        assertEquals(3, leases.size());
        assertEquals(3, guard.circuitStatus().activeProbes());
        race(16, () -> leases.forEach(l -> l.complete(Outcome.SUCCESS)));
        assertEquals(CLOSED, guard.circuitStatus().state());
        assertEquals(0, guard.activeCalls());
        assertEquals(0, guard.circuitStatus().activeProbes());
    }

    @Test
    void concurrencyRejectionReturnsUnusedProbe() {
        var clock = new ManualClock(0);
        var circuit = count(1, 1, 10_000, 1);
        var guard = guard(circuit, clock);
        var old = lease(guard);
        lease(guard).complete(Outcome.FAILURE);
        assertTrue(guard.update(0, new LocalPolicy("route", "policy", 1, List.of(), circuit)).applied());
        clock.advance(ns(10));
        assertEquals(Admission.Reason.CONCURRENCY_LIMITED,
                assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).reason());
        assertEquals(0, guard.circuitStatus().activeProbes());
        old.close();
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
    }

    @Test
    void rateRejectionReturnsUnusedProbeAndDoesNotCountAsFailure() {
        var clock = new ManualClock(0);
        var p = new LocalPolicy("route", "policy", 2,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1, ns(20), 1))), count(1, 1, 10_000, 1));
        var guard = new LocalGuard(p, clock, () -> 0);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        assertEquals(Admission.Reason.RATE_LIMITED,
                assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).reason());
        assertEquals(HALF_OPEN, guard.circuitStatus().state());
        assertEquals(0, guard.circuitStatus().activeProbes());
        assertEquals(0, guard.activeCalls());
        clock.advance(ns(10));
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -50, Long.MAX_VALUE - 5})
    void timeBucketsExpireAndSkipLargeIdleIntervals(long start) {
        var clock = new ManualClock(start);
        var p = new CircuitPolicy(CircuitPolicy.WindowType.TIME, 3, ns(10),
                3, 10_000, 10_000, ns(50), ns(10), Duration.ZERO, 1, ns(100));
        var guard = guard(p, clock);
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        lease(guard).complete(Outcome.SUCCESS);
        clock.advance(ns(19));
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(3, guard.circuitStatus().calls());
        assertEquals(1, guard.circuitStatus().failures());
        clock.advance(ns(1));
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(3, guard.circuitStatus().calls());
        assertEquals(0, guard.circuitStatus().failures());
        clock.advance(ns(1_000_000));
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(1, guard.circuitStatus().calls());
    }

    @Test
    void timeWindowCanOpenOnFailureRatio() {
        var clock = new ManualClock(0);
        var p = new CircuitPolicy(CircuitPolicy.WindowType.TIME, 3, ns(10),
                2, 5_000, 10_000, ns(50), ns(10), Duration.ZERO, 1, ns(100));
        var guard = guard(p, clock);
        lease(guard).complete(Outcome.SUCCESS);
        lease(guard).complete(Outcome.FAILURE);
        assertEquals(OPEN, guard.circuitStatus().state());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failingCompletionSourceStillReleasesPhysicalProbe(boolean clockFailure) {
        var clock = new ManualClock(0);
        var fail = new AtomicBoolean();
        var guard = new LocalGuard(policy(count(1, 1, 10_000, 1)), () -> {
            if (clockFailure && fail.get()) throw new IllegalStateException("测试时钟故障");
            return clock.nanoTime();
        }, () -> {
            if (!clockFailure && fail.get()) throw new IllegalStateException("测试随机源故障");
            return 0;
        });
        lease(guard).complete(Outcome.FAILURE);
        clock.advance(ns(10));
        var probe = lease(guard);
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> probe.complete(Outcome.SUCCESS));
        assertFalse(probe.complete(Outcome.SUCCESS));
        assertEquals(0, guard.activeCalls());
        assertEquals(0, guard.circuitStatus().activeProbes());
        assertEquals(0, guard.circuitStatus().successfulProbes());
        fail.set(false);
        lease(guard).complete(Outcome.SUCCESS);
        assertEquals(CLOSED, guard.circuitStatus().state());
    }

    @Test
    void countWindowMatchesIndependentCompletionModel() {
        var clock = new ManualClock(0);
        var guard = guard(count(7, 5, 6_000, 1), clock);
        var model = new ArrayDeque<Integer>();
        var random = new Random(741);
        for (int i = 0; i < 2_000; i++) {
            if (guard.circuitStatus().state() == OPEN) {
                clock.advance(ns(10));
                lease(guard).complete(Outcome.SUCCESS);
                model.clear();
            }
            var call = lease(guard);
            Outcome outcome = Outcome.values()[random.nextInt(4)];
            boolean slow = random.nextBoolean();
            clock.advance(ns(slow ? 50 : 1));
            call.complete(outcome);
            if (outcome == Outcome.SUCCESS || outcome == Outcome.FAILURE) {
                if (model.size() == 7) model.removeFirst();
                model.addLast((outcome == Outcome.FAILURE ? 1 : 0) | (slow ? 2 : 0));
            }
            long failures = model.stream().filter(flags -> (flags & 1) != 0).count();
            long slowCalls = model.stream().filter(flags -> (flags & 2) != 0).count();
            boolean open = model.size() >= 5 && (failures * 10_000 >= model.size() * 6_000
                    || slowCalls * 10_000 >= model.size() * 5_000);
            assertEquals(model.size(), guard.circuitStatus().calls());
            assertEquals(failures, guard.circuitStatus().failures());
            assertEquals(slowCalls, guard.circuitStatus().slowCalls());
            assertEquals(open ? OPEN : CLOSED, guard.circuitStatus().state());
        }
    }

    @Test
    void delayedBookkeepingDoesNotTurnAlreadyFinishedCallIntoSlowCall() throws Exception {
        var clock = new ManualClock(0);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var block = new AtomicBoolean();
        var guard = new LocalGuard(policy(count(2, 2, 10_000, 1)), clock, () -> {
            if (block.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("随机源未被释放");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
            }
            return 0;
        });
        var first = lease(guard);
        var executor = Executors.newSingleThreadExecutor();
        try {
            block.set(true);
            var completion = executor.submit(() -> first.complete(Outcome.SUCCESS));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            clock.advance(ns(100));
            lease(guard).complete(Outcome.SUCCESS);
            release.countDown();
            assertTrue(completion.get(5, TimeUnit.SECONDS));
            assertEquals(2, guard.circuitStatus().calls());
            assertEquals(0, guard.circuitStatus().slowCalls());
            assertEquals(CLOSED, guard.circuitStatus().state());
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void rejectsInvalidAndUnboundedCircuitParameters() {
        assertThrows(IllegalArgumentException.class, () -> count(0, 1, 5_000, 1));
        assertThrows(IllegalArgumentException.class, () -> count(65_537, 1, 5_000, 1));
        assertThrows(IllegalArgumentException.class, () -> count(2, 3, 5_000, 1));
        assertThrows(IllegalArgumentException.class, () -> count(2, 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> count(2, 1, 10_001, 1));
        assertThrows(IllegalArgumentException.class, () -> count(2, 1, 5_000, 0));
        assertThrows(IllegalArgumentException.class, () -> new CircuitPolicy(CircuitPolicy.WindowType.TIME,
                1_025, ns(1), 1, 1, 1, ns(1), ns(1), Duration.ZERO, 1, ns(1)));
        assertThrows(IllegalArgumentException.class, () -> new CircuitPolicy(CircuitPolicy.WindowType.TIME,
                2, ns(Long.MAX_VALUE / 4), 1, 1, 1, ns(1), ns(1), Duration.ZERO, 1, ns(1)));
        assertThrows(IllegalArgumentException.class, () -> new CircuitPolicy(CircuitPolicy.WindowType.COUNT,
                1, ns(1), 1, 1, 1, ns(1), ns(1), Duration.ZERO, 1, ns(1)));
        assertThrows(IllegalArgumentException.class, () -> new CircuitPolicy(CircuitPolicy.WindowType.COUNT,
                1, Duration.ZERO, 1, 1, 1, ns(1), ns(Long.MAX_VALUE / 4), ns(1), 1, ns(1)));
        assertThrows(IllegalArgumentException.class, () -> new CircuitPolicy(CircuitPolicy.WindowType.COUNT,
                1, Duration.ZERO, 1, 1, 1, Duration.ofSeconds(Long.MAX_VALUE), ns(1), Duration.ZERO, 1, ns(1)));
    }
}
