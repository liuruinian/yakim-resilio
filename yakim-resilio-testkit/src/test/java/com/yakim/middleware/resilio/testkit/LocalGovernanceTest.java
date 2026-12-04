package com.yakim.middleware.resilio.testkit;

import com.yakim.middleware.resilio.core.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class LocalGovernanceTest {
    private static final Duration SECOND = Duration.ofSeconds(1);

    @ParameterizedTest
    @ValueSource(longs = {0, -500, Long.MAX_VALUE - 5, Long.MIN_VALUE + 5})
    void burstBoundaryAndTimerWrap(long start) {
        var clock = new ManualClock(start);
        var limiter = new GcraLimiter(new RateLimit(1, Duration.ofNanos(10), 3), clock);
        for (int i = 0; i < 3; i++) assertEquals(0, limiter.tryAcquire());
        assertEquals(10, limiter.tryAcquire());
        clock.advance(Duration.ofNanos(9));
        assertEquals(1, limiter.tryAcquire());
        clock.advance(Duration.ofNanos(1));
        assertEquals(0, limiter.tryAcquire());
        assertEquals(10, limiter.tryAcquire());
        clock.advance(Duration.ofDays(365));
        for (int i = 0; i < 3; i++) assertEquals(0, limiter.tryAcquire());
        assertEquals(10, limiter.tryAcquire());
    }

    @Test
    void conservativeRoundingAndValidation() {
        assertEquals(333_333_334, new RateLimit(3, SECOND, 1).intervalNanos());
        assertEquals(1, new RateLimit(Long.MAX_VALUE, Duration.ofNanos(1), 1).intervalNanos());
        assertThrows(IllegalArgumentException.class, () -> new RateLimit(0, SECOND, 1));
        assertThrows(IllegalArgumentException.class, () -> new RateLimit(1, Duration.ZERO, 1));
        assertThrows(IllegalArgumentException.class, () -> new RateLimit(1, SECOND, 0));
        assertThrows(IllegalArgumentException.class, () -> new RateLimit(1, Duration.ofSeconds(Long.MAX_VALUE), 1));
        assertThrows(IllegalArgumentException.class, () -> new RateLimit(1, Duration.ofNanos(Long.MAX_VALUE), 2));
        assertThrows(IllegalArgumentException.class, () -> new ManualClock(0).advance(Duration.ofNanos(-1)));
    }

    @Test
    void fixedClockContentionCannotOverAdmit() throws Exception {
        var limiter = new GcraLimiter(new RateLimit(10, SECOND, 37), new ManualClock(0));
        var accepted = new AtomicInteger();
        race(16, () -> {
            for (int i = 0; i < 1_000; i++) {
                if (limiter.tryAcquire() == 0) accepted.incrementAndGet();
            }
        });
        assertEquals(37, accepted.get());
    }

    @Test
    void deterministicSlidingIntervalBound() {
        var clock = new ManualClock(0);
        var limiter = new GcraLimiter(new RateLimit(1, Duration.ofNanos(13), 4), clock);
        var times = new ArrayList<Long>();
        for (long now = 0; now < 1_000; now++) {
            for (int attempt = 0; attempt < 7; attempt++) {
                if (limiter.tryAcquire() == 0) times.add(now);
            }
            clock.advance(Duration.ofNanos(1));
        }
        for (int i = 0; i < times.size(); i++) {
            for (int j = i; j < times.size(); j++) {
                assertTrue(j - i + 1 <= 4 + (times.get(j) - times.get(i)) / 13);
            }
        }
    }

    @Test
    void rateRejectionReleasesConcurrency() {
        var guard = guard(1, List.of(rule("rate", 1)));
        lease(guard).complete(Outcome.SUCCESS);
        var rejection = assertInstanceOf(Admission.Rejected.class, guard.tryAcquire());
        assertEquals(Admission.Reason.RATE_LIMITED, rejection.reason());
        assertEquals(1_000_000_000L, rejection.retryAfterNanos());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void concurrencyRejectionDoesNotConsumeRate() {
        var guard = guard(1, List.of(rule("rate", 2)));
        var first = lease(guard);
        var rejection = assertInstanceOf(Admission.Rejected.class, guard.tryAcquire());
        assertEquals(Admission.Reason.CONCURRENCY_LIMITED, rejection.reason());
        first.close();
        lease(guard).close();
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void laterRateRejectionDoesNotRefundEarlierRate() {
        var guard = guard(1, List.of(rule("first", 2), rule("second", 1)));
        lease(guard).close();
        assertEquals("second", assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).policyId());
        assertEquals("first", assertInstanceOf(Admission.Rejected.class, guard.tryAcquire()).policyId());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void competingCompletionReleasesExactlyOnce() throws Exception {
        var guard = guard(1, List.of());
        var lease = lease(guard);
        var completed = new AtomicInteger();
        race(16, () -> {
            if (lease.complete(Outcome.FAILURE)) completed.incrementAndGet();
            lease.close();
        });
        assertEquals(1, completed.get());
        assertEquals(0, guard.activeCalls());
        assertEquals(Outcome.FAILURE, lease.outcome().orElseThrow());
        assertFalse(lease.complete(Outcome.SUCCESS));
        lease(guard).close();
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void concurrentOccupancyIsBounded() throws Exception {
        var guard = guard(3, List.of());
        var leases = new ConcurrentLinkedQueue<Lease>();
        race(16, () -> {
            if (guard.tryAcquire() instanceof Admission.Allowed allowed) leases.add(allowed.lease());
        });
        assertEquals(3, leases.size());
        assertEquals(3, guard.activeCalls());
        leases.forEach(Lease::close);
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void synchronousUsageNeverRetriesBusinessAndPreservesOriginalFailure() {
        var guard = guard(1, List.of());
        var calls = new AtomicInteger();
        var lease = lease(guard);
        assertThrows(IllegalStateException.class, () -> {
            try (lease) {
                calls.incrementAndGet();
                try {
                    throw new IllegalStateException("业务失败");
                } catch (RuntimeException ex) {
                    lease.complete(Outcome.FAILURE);
                    throw ex;
                }
            }
        });
        assertEquals(1, calls.get());
        assertEquals(Outcome.FAILURE, lease.outcome().orElseThrow());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void clockFailureCannotLeakConcurrency() {
        var reads = new AtomicInteger();
        var guard = new LocalGuard(new LocalPolicy("route", "policy", 1, List.of(rule("rate", 1))), () -> {
            if (reads.incrementAndGet() > 1) throw new IllegalStateException("时钟不可用");
            return 0;
        });
        assertThrows(IllegalStateException.class, guard::tryAcquire);
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void policiesAreImmutableAndBounded() {
        var rules = new ArrayList<>(List.of(rule("r", 1)));
        var policy = new LocalPolicy("route", "policy", 1, rules);
        rules.clear();
        assertEquals(1, policy.rateRules().size());
        assertThrows(UnsupportedOperationException.class, () -> policy.rateRules().clear());
        assertThrows(IllegalArgumentException.class, () -> guard(0, List.of()));
        assertThrows(IllegalArgumentException.class, () -> guard(1, List.of(rule("r", 1), rule("r", 1))));
        assertThrows(IllegalArgumentException.class, () -> guard(1,
                IntStream.range(0, 9).mapToObj(i -> rule("r" + i, 1)).toList()));
    }

    private static LocalPolicy.RateRule rule(String id, int burst) {
        return new LocalPolicy.RateRule(id, new RateLimit(1, SECOND, burst));
    }

    private static LocalGuard guard(int concurrency, List<LocalPolicy.RateRule> rules) {
        return new LocalGuard(new LocalPolicy("route:orders", "orders", concurrency, rules), new ManualClock(0));
    }

    private static Lease lease(LocalGuard guard) {
        return assertInstanceOf(Admission.Allowed.class, guard.tryAcquire()).lease();
    }

    private static void race(int threads, Runnable action) throws Exception {
        var executor = Executors.newFixedThreadPool(threads);
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(threads);
        try {
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("等待起跑超时");
                    action.run();
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) future.get(15, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
