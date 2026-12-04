package com.yakim.middleware.resilio.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.LocalGuard;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.RateLimit;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class GovernedGlobalFilterTest {
    private static final String ROUTE = "orders-route";
    private static final String RESOURCE = "gateway.orders";

    private LocalGuard guard;
    private CountingSource source;
    private AtomicInteger chainCalls;

    @BeforeEach
    void setUp() {
        guard = new LocalGuard(new LocalPolicy(RESOURCE, "p", 4,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1000, Duration.ofSeconds(10), 100))), null),
                NanoClock.system());
        source = new CountingSource(guard);
        chainCalls = new AtomicInteger();
    }

    private GovernedGlobalFilter filter(GovernancePolicySource policySource, boolean failClosed) {
        return new GovernedGlobalFilter(policySource, failClosed, Map.of(ROUTE, RESOURCE));
    }

    private MockServerWebExchange exchange(String routeId) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/orders/42").build());
        if (routeId != null) {
            exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR,
                    Route.async().id(routeId).uri(URI.create("http://backend")).predicate(e -> true).build());
        }
        return exchange;
    }

    private reactor.core.publisher.Mono<Void> run(int status, MockServerWebExchange exchange, GovernedGlobalFilter filter) {
        return filter.filter(exchange, request -> {
            chainCalls.incrementAndGet();
            request.getResponse().setStatusCode(HttpStatus.valueOf(status));
            return Mono.empty();
        });
    }

    @Test
    void governedRouteAdmittedOnceAndReleased() {
        var exchange = exchange(ROUTE);
        StepVerifier.create(run(200, exchange, filter(source, true))).verifyComplete();
        assertEquals(1, chainCalls.get());
        assertEquals(1, source.acquires.get());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void routeNotListedIsNotGoverned() {
        var exchange = exchange("other-route");
        StepVerifier.create(run(200, exchange, filter(source, true))).verifyComplete();
        assertEquals(1, chainCalls.get());
        assertEquals(0, source.acquires.get());
    }

    @Test
    void missingRouteAttributeIsPassedThrough() {
        StepVerifier.create(run(200, exchange(null), filter(source, true))).verifyComplete();
        assertEquals(1, chainCalls.get());
        assertEquals(0, source.acquires.get());
    }

    @Test
    void rateRejectionReturns429WithoutForwarding() {
        var exhausted = new LocalGuard(new LocalPolicy(RESOURCE, "p", 4,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1, Duration.ofSeconds(10), 1))), null),
                NanoClock.system());
        assertInstanceOf(Admission.Allowed.class, exhausted.tryAcquire()).lease().close();
        var exchange = exchange(ROUTE);
        StepVerifier.create(run(200, exchange, filter(new CountingSource(exhausted), true))).verifyComplete();
        assertEquals(429, exchange.getResponse().getStatusCode().value());
        assertEquals("10", exchange.getResponse().getHeaders().getFirst("Retry-After"));
        assertEquals("{\"error\":\"RATE_LIMITED\",\"retryAfterSeconds\":10}",
                exchange.getResponse().getBodyAsString().block());
        assertEquals(0, chainCalls.get());
        assertEquals(0, exhausted.activeCalls());
    }

    @Test
    void missingPolicyDeniedOrPassedThroughByConfig() {
        var denied = exchange(ROUTE);
        StepVerifier.create(run(200, denied, filter(new CountingSource(null), true))).verifyComplete();
        assertEquals(503, denied.getResponse().getStatusCode().value());
        assertEquals("{\"error\":\"NO_POLICY\"}", denied.getResponse().getBodyAsString().block());
        assertEquals(0, chainCalls.get());

        StepVerifier.create(run(200, exchange(ROUTE), filter(new CountingSource(null), false))).verifyComplete();
        assertEquals(1, chainCalls.get());
    }

    @Test
    void errorCountsAsFailureAndReleases() {
        var filter = filter(source, true);
        var failing = (org.springframework.cloud.gateway.filter.GatewayFilterChain) request ->
                Mono.error(new IllegalStateException("上游失败"));
        StepVerifier.create(filter.filter(exchange(ROUTE), failing)).verifyErrorMessage("上游失败");
        assertEquals(0, guard.activeCalls());
        // 异常不会泄漏并发占位：后续仍可正常准入。
        assertInstanceOf(Admission.Allowed.class, guard.tryAcquire()).lease().close();
    }

    @Test
    void clientErrorIsNotCountedAsFailure() {
        var filter = filter(source, true);
        for (int i = 0; i < 3; i++) StepVerifier.create(run(404, exchange(ROUTE), filter)).verifyComplete();
        var ok = exchange(ROUTE);
        StepVerifier.create(run(200, ok, filter)).verifyComplete();
        assertEquals(200, ok.getResponse().getStatusCode().value());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void cancellationReleasesAndEachSubscriptionHasOwnLease() {
        var filter = filter(source, true);
        var publisher = filter.filter(exchange(ROUTE), (org.springframework.cloud.gateway.filter.GatewayFilterChain)
                request -> Mono.never());
        var first = publisher.subscribe();
        var second = publisher.subscribe();
        assertEquals(2, source.acquires.get());
        assertEquals(2, guard.activeCalls());
        first.dispose();
        assertEquals(1, guard.activeCalls());
        second.dispose();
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
