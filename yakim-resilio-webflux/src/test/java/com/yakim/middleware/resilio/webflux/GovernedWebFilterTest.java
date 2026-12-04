package com.yakim.middleware.resilio.webflux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.CircuitPolicy;
import com.yakim.middleware.resilio.core.LocalGuard;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.RateLimit;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class GovernedWebFilterTest {
    private static final String RESOURCE = "demo.request";

    private LocalGuard guard;
    private CountingSource source;
    private AtomicInteger chainCalls;

    @BeforeEach
    void setUp() {
        guard = new LocalGuard(policy(4), NanoClock.system());
        source = new CountingSource(guard);
        chainCalls = new AtomicInteger();
    }

    private static LocalPolicy policy(int maxConcurrent) {
        return new LocalPolicy(RESOURCE, "p", maxConcurrent,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1000, Duration.ofSeconds(10), 100))), circuit());
    }

    private static CircuitPolicy circuit() {
        return new CircuitPolicy(CircuitPolicy.WindowType.COUNT, 4, Duration.ZERO, 2, 5_000, 10_000,
                Duration.ofSeconds(60), Duration.ofMillis(100), Duration.ZERO, 2, Duration.ofSeconds(1));
    }

    private GovernedWebFilter filter(GovernancePolicySource policySource, boolean failClosed) {
        return new GovernedWebFilter(policySource, failClosed, Map.of("/api/demo/{id}", RESOURCE));
    }

    private MockServerWebExchange exchange(String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(path).build());
    }

    private WebFilterChain chain(int status) {
        return request -> {
            chainCalls.incrementAndGet();
            request.getResponse().setStatusCode(HttpStatus.valueOf(status));
            return Mono.empty();
        };
    }

    private WebFilterChain passthrough() { return chain(200); }

    @Test
    void admittedRequestRunsChainOnceAndReleases() {
        var exchange = exchange("/api/demo/42");
        StepVerifier.create(filter(source, true).filter(exchange, passthrough())).verifyComplete();
        assertEquals(1, chainCalls.get());
        assertEquals(1, source.acquires.get());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void unmatchedRouteIsNotGoverned() {
        var exchange = exchange("/other/path");
        StepVerifier.create(filter(source, true).filter(exchange, passthrough())).verifyComplete();
        assertEquals(1, chainCalls.get());
        assertEquals(0, source.acquires.get());
    }

    @Test
    void rateRejectionReturns429AndNeverCallsChain() {
        var exhausted = new LocalGuard(new LocalPolicy(RESOURCE, "p", 4,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1, Duration.ofSeconds(10), 1))), null),
                NanoClock.system());
        assertInstanceOf(Admission.Allowed.class, exhausted.tryAcquire()).lease().close();
        var exchange = exchange("/api/demo/42");
        StepVerifier.create(filter(new CountingSource(exhausted), true).filter(exchange, passthrough())).verifyComplete();
        assertEquals(429, exchange.getResponse().getStatusCode().value());
        assertEquals("10", exchange.getResponse().getHeaders().getFirst("Retry-After"));
        assertEquals("{\"error\":\"RATE_LIMITED\",\"retryAfterSeconds\":10}",
                exchange.getResponse().getBodyAsString().block());
        assertEquals(0, chainCalls.get());
        assertEquals(0, exhausted.activeCalls());
    }

    @Test
    void concurrencyRejectionReturns503() {
        var single = new LocalGuard(new LocalPolicy(RESOURCE, "p", 1, List.of(), null), NanoClock.system());
        var held = assertInstanceOf(Admission.Allowed.class, single.tryAcquire()).lease();
        var exchange = exchange("/api/demo/42");
        try {
            StepVerifier.create(filter(new CountingSource(single), true).filter(exchange, passthrough())).verifyComplete();
            assertEquals(503, exchange.getResponse().getStatusCode().value());
            assertEquals(0, chainCalls.get());
        } finally {
            held.close();
        }
        assertEquals(0, single.activeCalls());
    }

    @Test
    void missingPolicyIsDeniedByDefaultAndCanPassThrough() {
        var denied = exchange("/api/demo/42");
        StepVerifier.create(filter(new CountingSource(null), true).filter(denied, passthrough())).verifyComplete();
        assertEquals(503, denied.getResponse().getStatusCode().value());
        assertEquals("{\"error\":\"NO_POLICY\"}", denied.getResponse().getBodyAsString().block());
        assertEquals(0, chainCalls.get());

        StepVerifier.create(filter(new CountingSource(null), false).filter(exchange("/api/demo/42"), passthrough()))
                .verifyComplete();
        assertEquals(1, chainCalls.get());
    }

    @Test
    void errorSignalCountsAsFailureAndReleases() {
        var filter = filter(source, true);
        WebFilterChain failing = request -> Mono.error(new IllegalStateException("业务失败"));
        StepVerifier.create(filter.filter(exchange("/api/demo/1"), failing)).verifyErrorMessage("业务失败");
        assertEquals(0, guard.activeCalls());
        // 两次失败达到 minCalls=2 后熔断打开。
        StepVerifier.create(filter.filter(exchange("/api/demo/1"), failing)).verifyError();
        var blocked = exchange("/api/demo/1");
        StepVerifier.create(filter.filter(blocked, passthrough())).verifyComplete();
        assertEquals(503, blocked.getResponse().getStatusCode().value());
        assertTrue(blocked.getResponse().getBodyAsString().block().startsWith("{\"error\":\"CIRCUIT_OPEN\""));
    }

    @Test
    void clientErrorIsNotCountedAsFailure() {
        var filter = filter(source, true);
        for (int i = 0; i < 3; i++) {
            StepVerifier.create(filter.filter(exchange("/api/demo/1"), chain(404))).verifyComplete();
        }
        var allowed = exchange("/api/demo/1");
        StepVerifier.create(filter.filter(allowed, passthrough())).verifyComplete();
        assertEquals(200, allowed.getResponse().getStatusCode().value());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void cancellationReleasesLeaseExactlyOnceAndDoesNotOpenCircuit() {
        var filter = filter(source, true);
        // 永不完成的业务流：订阅后立即取消。
        WebFilterChain hanging = request -> Mono.never();
        var pending = filter.filter(exchange("/api/demo/1"), hanging).subscribe();
        assertEquals(1, guard.activeCalls());
        pending.dispose();
        assertEquals(0, guard.activeCalls());
        // 取消不计失败：再多两次取消也不会打开熔断。
        for (int i = 0; i < 2; i++) {
            filter.filter(exchange("/api/demo/1"), request -> Mono.never()).subscribe().dispose();
        }
        var allowed = exchange("/api/demo/1");
        StepVerifier.create(filter.filter(allowed, passthrough())).verifyComplete();
        assertEquals(200, allowed.getResponse().getStatusCode().value());
    }

    @Test
    void eachSubscriptionGetsItsOwnLease() {
        var filter = filter(source, true);
        var chain = new WebFilterChain() {
            @Override public Mono<Void> filter(ServerWebExchange exchange) {
                chainCalls.incrementAndGet();
                return Mono.never();
            }
        };
        var publisher = filter.filter(exchange("/api/demo/1"), chain);
        var first = publisher.subscribe();
        var second = publisher.subscribe();
        assertEquals(2, source.acquires.get());
        assertEquals(2, guard.activeCalls());
        first.dispose();
        assertEquals(1, guard.activeCalls());
        second.dispose();
        assertEquals(0, guard.activeCalls());
        assertEquals(2, chainCalls.get());
    }

    @Test
    void staleLeaseCannotDoubleReleaseWhenSignalRepeats() {
        var filter = filter(source, true);
        StepVerifier.create(filter.filter(exchange("/api/demo/1"), passthrough())).verifyComplete();
        // 正常完成后并发块被释放且不为负。
        assertEquals(0, guard.activeCalls());
        StepVerifier.create(filter.filter(exchange("/api/demo/1"), passthrough())).verifyComplete();
        assertEquals(0, guard.activeCalls());
    }

    /** 计数包装来源；guard 为空表示该资源没有有效策略。 */
    static final class CountingSource implements GovernancePolicySource {
        private final LocalGuard guard;
        final AtomicInteger acquires = new AtomicInteger();

        CountingSource(LocalGuard guard) { this.guard = guard; }

        @Override public Optional<Admission> acquire(String resourceKey) {
            if (guard == null || !RESOURCE.equals(resourceKey)) return Optional.empty();
            acquires.incrementAndGet();
            return Optional.of(guard.tryAcquire());
        }
    }
}
