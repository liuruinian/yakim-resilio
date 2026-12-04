package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ResilioReactiveCircuitBreakerFactoryTest {
    private AtomicLong now;
    private ResilioReactiveCircuitBreakerFactory factory;

    @BeforeEach
    void setUp() {
        now = new AtomicLong();
        factory = new ResilioReactiveCircuitBreakerFactory(now::get);
    }

    private void configureSensitive(String id) {
        factory.configure(builder -> builder.setSlidingWindowSize(2).setMinimumNumberOfCalls(1)
                .setFailureRateThreshold(50f), id);
    }

    @Test
    void monoSuccessCompletes() {
        var fallbackCalls = new AtomicInteger();
        var breaker = factory.create("orders");
        StepVerifier.create(breaker.run(Mono.just("ok"), failure -> {
            fallbackCalls.incrementAndGet();
            return Mono.just("fallback");
        })).expectNext("ok").verifyComplete();
        assertEquals(0, fallbackCalls.get());
    }

    @Test
    void monoErrorIsRecordedBeforeFallbackAndOpensCircuit() {
        configureSensitive("orders");
        var breaker = factory.create("orders");
        for (int i = 0; i < 1; i++) {
            StepVerifier.create(breaker.run(Mono.error(new IllegalStateException("boom")),
                    failure -> Mono.just("fallback"))).expectNext("fallback").verifyComplete();
        }
        // 失败已记账：下一次直接拒绝，且不再订阅上游。
        var subscribed = new AtomicInteger();
        StepVerifier.create(breaker.run(Mono.fromSupplier(() -> {
            subscribed.incrementAndGet();
            return "should-not-run";
        }), failure -> Mono.just("fallback"))).expectNext("fallback").verifyComplete();
        assertEquals(0, subscribed.get());
    }

    @Test
    void cancelRecordsCancelledNotFailure() {
        configureSensitive("orders");
        var breaker = factory.create("orders");
        var disposable = breaker.run(Mono.never(), null).subscribe();
        disposable.dispose();
        // 取消不记失败：仍可正常调用。
        StepVerifier.create(breaker.run(Mono.just("ok"), null)).expectNext("ok").verifyComplete();
    }

    @Test
    void openCircuitEmitsCircuitOpenExceptionToFallback() {
        configureSensitive("orders");
        var breaker = factory.create("orders");
        StepVerifier.create(breaker.run(Mono.error(new IllegalStateException("boom")),
                failure -> Mono.just("fallback"))).expectNext("fallback").verifyComplete();
        var seen = new AtomicReference<Throwable>();
        StepVerifier.create(breaker.run(Mono.just("x"), failure -> {
            seen.set(failure);
            return Mono.empty();
        })).verifyComplete();
        assertInstanceOf(CircuitOpenException.class, seen.get());
        assertTrue(((CircuitOpenException) seen.get()).retryAfterNanos() > 0);
    }

    @Test
    void fluxCompletesAndCountsSuccess() {
        var breaker = factory.create("stream");
        StepVerifier.create(breaker.run(Flux.just(1, 2, 3), null)).expectNext(1, 2, 3).verifyComplete();
    }

    @Test
    void eachSubscriptionIsAdmittedIndependently() {
        var breaker = factory.create("orders");
        var mono = breaker.run(Mono.never(), null);
        var first = mono.subscribe();
        var second = mono.subscribe();
        first.dispose();
        second.dispose();
        // 两个订阅各自取额、各自按取消结算；不应污染后续调用。
        StepVerifier.create(breaker.run(Mono.just("ok"), null)).expectNext("ok").verifyComplete();
    }
}
