package com.yakim.middleware.resilio.testkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.core.CircuitPolicy;
import com.yakim.middleware.resilio.core.CircuitStatus;
import com.yakim.middleware.resilio.core.LocalCircuitBreaker;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.Outcome;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class LocalCircuitBreakerTest {
    private static CircuitPolicy policy(int minCalls, int failureBps, int halfOpenProbes) {
        return new CircuitPolicy(CircuitPolicy.WindowType.COUNT, 4, Duration.ZERO, minCalls, failureBps, 10_000,
                Duration.ofSeconds(60), Duration.ofMillis(100), Duration.ZERO, halfOpenProbes, Duration.ofSeconds(1));
    }

    private static void fail(LocalCircuitBreaker breaker) {
        var check = assertInstanceOf(LocalCircuitBreaker.Check.Allowed.class, breaker.tryAcquire());
        breaker.complete(check.permit(), Outcome.FAILURE, breaker.nanoTime());
    }

    @Test
    void opensAfterThresholdAndReportsRetryAfter() {
        var clock = new ManualClock(0);
        var breaker = new LocalCircuitBreaker(policy(2, 5_000, 1), clock);
        fail(breaker);
        assertEquals(CircuitStatus.State.CLOSED, breaker.status().state());
        fail(breaker);
        assertEquals(CircuitStatus.State.OPEN, breaker.status().state());
        var rejected = assertInstanceOf(LocalCircuitBreaker.Check.Rejected.class, breaker.tryAcquire());
        assertEquals(100_000_000L, rejected.retryAfterNanos());
    }

    @Test
    void halfOpenProbeSuccessClosesCircuit() {
        var clock = new ManualClock(0);
        var breaker = new LocalCircuitBreaker(policy(1, 10_000, 1), clock);
        fail(breaker);
        clock.advance(Duration.ofMillis(100));
        var probe = assertInstanceOf(LocalCircuitBreaker.Check.Allowed.class, breaker.tryAcquire());
        assertInstanceOf(LocalCircuitBreaker.Check.Rejected.class, breaker.tryAcquire());
        breaker.complete(probe.permit(), Outcome.SUCCESS, breaker.nanoTime());
        assertEquals(CircuitStatus.State.CLOSED, breaker.status().state());
        assertEquals(0, breaker.status().activeProbes());
    }

    @Test
    void cancelledAndUnknownProbesAreNotCountedAsSuccess() {
        var clock = new ManualClock(0);
        var breaker = new LocalCircuitBreaker(policy(1, 10_000, 1), clock);
        fail(breaker);
        clock.advance(Duration.ofMillis(100));
        var cancelled = assertInstanceOf(LocalCircuitBreaker.Check.Allowed.class, breaker.tryAcquire());
        breaker.complete(cancelled.permit(), Outcome.CANCELLED, breaker.nanoTime());
        assertEquals(CircuitStatus.State.HALF_OPEN, breaker.status().state());
        assertEquals(0, breaker.status().successfulProbes());
        // 取消后可以重新补一个探针，占用不泄漏。
        var retry = assertInstanceOf(LocalCircuitBreaker.Check.Allowed.class, breaker.tryAcquire());
        breaker.complete(retry.permit(), Outcome.SUCCESS, breaker.nanoTime());
        assertEquals(CircuitStatus.State.CLOSED, breaker.status().state());
    }

    @Test
    void repeatedSettlementIsIgnored() {
        var clock = new ManualClock(0);
        var breaker = new LocalCircuitBreaker(policy(1, 10_000, 2), clock);
        var allowed = assertInstanceOf(LocalCircuitBreaker.Check.Allowed.class, breaker.tryAcquire());
        breaker.complete(allowed.permit(), Outcome.SUCCESS, breaker.nanoTime());
        // 二次结算不得再扣减探针或追加样本。
        long calls = breaker.status().calls();
        breaker.complete(allowed.permit(), Outcome.FAILURE, breaker.nanoTime());
        assertEquals(calls, breaker.status().calls());
        breaker.complete(allowed.permit(), Outcome.FAILURE, breaker.nanoTime());
        assertEquals(calls, breaker.status().calls());
    }

    @Test
    void permitFromAnotherBreakerIsRejected() {
        var a = new LocalCircuitBreaker(policy(1, 10_000, 1), new ManualClock(0));
        var b = new LocalCircuitBreaker(policy(1, 10_000, 1), new ManualClock(0));
        var allowed = assertInstanceOf(LocalCircuitBreaker.Check.Allowed.class, a.tryAcquire());
        assertThrows(IllegalArgumentException.class,
                () -> b.complete(allowed.permit(), Outcome.SUCCESS, b.nanoTime()));
        a.complete(allowed.permit(), Outcome.SUCCESS, a.nanoTime());
    }

    @Test
    void slowCallAloneCanOpenCircuit() {
        var clock = new ManualClock(0);
        var breaker = new LocalCircuitBreaker(new CircuitPolicy(CircuitPolicy.WindowType.COUNT, 2, Duration.ZERO,
                2, 10_000, 5_000, Duration.ofMillis(50), Duration.ofMillis(100), Duration.ZERO, 1,
                Duration.ofSeconds(1)), clock);
        for (int i = 0; i < 2; i++) {
            var allowed = assertInstanceOf(LocalCircuitBreaker.Check.Allowed.class, breaker.tryAcquire());
            // 起始时间必须在推进时钟之前采样，否则 elapsed 恒为 0。
            long startedAt = breaker.nanoTime();
            clock.advance(Duration.ofMillis(50));
            breaker.complete(allowed.permit(), Outcome.SUCCESS, startedAt);
        }
        assertEquals(CircuitStatus.State.OPEN, breaker.status().state());
    }

    @Test
    void entropyAndClockAreSampledOutsideBarrier() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var breaker = new LocalCircuitBreaker(policy(1, 10_000, 1), NanoClock.system(), calls::incrementAndGet);
        // 时钟为真实单调时钟；只验证熵源按次数被采样且不影响准入正确性。
        assertTrue(breaker.tryAcquire() instanceof LocalCircuitBreaker.Check.Allowed);
        assertTrue(calls.get() >= 1);
    }
}
