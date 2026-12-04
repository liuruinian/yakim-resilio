package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ResilioCircuitBreakerFactoryTest {
    private AtomicLong now;
    private ResilioCircuitBreakerFactory factory;

    @BeforeEach
    void setUp() {
        now = new AtomicLong();
        factory = new ResilioCircuitBreakerFactory(now::get);
    }

    private void openOnFirstFailure(String id) {
        factory.configure(builder -> builder
                .setSlidingWindowSize(2)
                .setMinimumNumberOfCalls(1)
                .setFailureRateThreshold(50f), id);
        assertThrows(IllegalStateException.class,
                () -> factory.create(id).run(() -> { throw new IllegalStateException("boom"); }, null));
    }

    @Test
    void successReturnsValueAndSkipsFallback() {
        var fallbackCalls = new AtomicInteger();
        String value = factory.create("orders").run(() -> "ok", failure -> {
            fallbackCalls.incrementAndGet();
            return "fallback";
        });
        assertEquals("ok", value);
        assertEquals(0, fallbackCalls.get());
    }

    @Test
    void failureRethrowsOriginalWhenNoFallback() {
        var breaker = factory.create("orders");
        var failure = assertThrows(IllegalStateException.class,
                () -> breaker.run(() -> { throw new IllegalStateException("上游失败"); }, null));
        assertEquals("上游失败", failure.getMessage());
    }

    @Test
    void failureIsRecordedEvenWhenFallbackSucceeds() {
        factory.configure(builder -> builder
                .setSlidingWindowSize(2)
                .setMinimumNumberOfCalls(2)
                .setFailureRateThreshold(50f), "orders");
        var breaker = factory.create("orders");
        var fallbackCalls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            String value = breaker.run(() -> { throw new IllegalStateException("boom"); }, failure -> {
                fallbackCalls.incrementAndGet();
                return "fallback";
            });
            assertEquals("fallback", value);
        }
        assertEquals(2, fallbackCalls.get());
        // fallback 两次都成功，但原始失败已记账：熔断必须已打开。
        assertThrows(CircuitOpenException.class, () -> breaker.run(() -> "unexpected", null));
    }

    @Test
    void openCircuitSkipsCallAndPassesOpenExceptionToFallback() {
        openOnFirstFailure("orders");
        var breaker = factory.create("orders");
        var invoked = new AtomicInteger();
        var seen = new AtomicReference<Throwable>();
        String value = breaker.run(() -> {
            invoked.incrementAndGet();
            return "should-not-run";
        }, failure -> {
            seen.set(failure);
            return "fallback";
        });
        assertEquals("fallback", value);
        assertEquals(0, invoked.get());
        var open = assertInstanceOf(CircuitOpenException.class, seen.get());
        assertEquals("orders", open.circuitId());
        assertTrue(open.retryAfterNanos() > 0);
    }

    @Test
    void halfOpenAfterWaitDurationAllowsProbe() {
        factory.configure(builder -> builder
                .setSlidingWindowSize(2)
                .setMinimumNumberOfCalls(1)
                .setFailureRateThreshold(50f)
                .setWaitDurationInOpenState(java.time.Duration.ofMillis(50))
                .setPermittedNumberOfCallsInHalfOpenState(1), "orders");
        assertThrows(IllegalStateException.class,
                () -> factory.create("orders").run(() -> { throw new IllegalStateException("boom"); }, null));
        assertThrows(CircuitOpenException.class, () -> factory.create("orders").run(() -> "x", null));
        // 推进注入的单调时钟，越过 OPEN 等待后应允许探针。
        now.set(java.time.Duration.ofMillis(60).toNanos());
        assertEquals("ok", factory.create("orders").run(() -> "ok", null));
    }

    @Test
    void configureOnlyAffectsTargetId() {
        factory.configure(builder -> builder
                .setSlidingWindowSize(2).setMinimumNumberOfCalls(1).setFailureRateThreshold(50f), "a");
        var a = factory.create("a");
        var b = factory.create("b");
        assertThrows(IllegalStateException.class,
                () -> a.run(() -> { throw new IllegalStateException("boom"); }, null));
        assertThrows(CircuitOpenException.class, () -> a.run(() -> "x", null));
        // b 未配置，保持默认阈值，单次失败不会打开。
        assertThrows(IllegalStateException.class,
                () -> b.run(() -> { throw new IllegalStateException("boom"); }, null));
        assertEquals("ok", b.run(() -> "ok", null));
    }

    @Test
    void configureDefaultAppliesToNewIds() {
        factory.configureDefault(id -> ResilioCircuitConfig.builder().setMinimumNumberOfCalls(1)
                .setSlidingWindowSize(2).setFailureRateThreshold(50f).build());
        var breaker = factory.create("fresh");
        assertThrows(IllegalStateException.class,
                () -> breaker.run(() -> { throw new IllegalStateException("boom"); }, null));
        assertThrows(CircuitOpenException.class, () -> breaker.run(() -> "x", null));
    }

    @Test
    void stateIsSharedAcrossCreateCalls() {
        factory.configure(builder -> builder
                .setSlidingWindowSize(2).setMinimumNumberOfCalls(2).setFailureRateThreshold(50f), "shared");
        assertThrows(IllegalStateException.class,
                () -> factory.create("shared").run(() -> { throw new IllegalStateException("1"); }, null));
        // 重新 create 不应重置状态：第二次失败直接打开。
        assertThrows(IllegalStateException.class,
                () -> factory.create("shared").run(() -> { throw new IllegalStateException("2"); }, null));
        assertThrows(CircuitOpenException.class, () -> factory.create("shared").run(() -> "x", null));
        assertEquals(1, factory.size());
    }

    @Test
    void invalidThresholdFailsAtCreateTime() {
        factory.configureDefault(id -> ResilioCircuitConfig.builder().setFailureRateThreshold(0f).build());
        assertThrows(IllegalArgumentException.class, () -> factory.create("bad"));
        assertEquals(0, factory.size());
    }
}
