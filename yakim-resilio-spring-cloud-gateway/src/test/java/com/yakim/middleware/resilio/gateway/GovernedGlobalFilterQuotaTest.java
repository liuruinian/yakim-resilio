package com.yakim.middleware.resilio.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaResponseMark;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.LocalGuard;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.webflux.HeaderReactiveSubjectResolver;
import com.yakim.middleware.resilio.webflux.SharedQuotaBinding;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

/** 网关侧主体配额：资源键必须来自 routeId，且配额拒绝要释放本地占用。 */
class GovernedGlobalFilterQuotaTest {
    private static final String HEADER = "X-Resilio-Subject";
    private static final SharedQuotaRule RULE = new SharedQuotaRule(
            new SharedQuotaRef("prod", "login", "sms-code"), QuotaFailurePolicy.FAIL_CLOSED);

    private final LocalGuard guard = new LocalGuard(
            new LocalPolicy("route:sms", "p1", 1, List.of(), null), NanoClock.system());

    @Test
    void resourceKeyComesFromRouteIdAndRuleIsApplied() {
        AtomicReference<String> subject = new AtomicReference<>();
        AtomicReference<SharedQuotaRule> rule = new AtomicReference<>();
        GovernedGlobalFilter filter = filter((r, s) -> {
            rule.set(r);
            subject.set(s);
            return Mono.just(new QuotaDecision.Allowed(1));
        }, true);

        MockServerWebExchange exchange = exchange("alice", "sms-route");
        filter.filter(exchange, passThrough()).block();

        assertEquals("alice", subject.get());
        assertEquals(RULE, rule.get(), "门面必须收到 routeId 对应的整条规则");
        assertTrue(exchange.getResponse().getStatusCode() == null
                || !exchange.getResponse().getStatusCode().isError());
    }

    @Test
    void quotaRejectionReturns429AndReleasesTheLocalLease() {
        GovernedGlobalFilter filter = filter((r, s) -> Mono.just(new QuotaDecision.Limited(1_500_000_000L)), true);
        MockServerWebExchange first = exchange("alice", "sms-route");
        AtomicBoolean business = new AtomicBoolean();
        filter.filter(first, ex -> {
            business.set(true);
            return Mono.empty();
        }).block();

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, first.getResponse().getStatusCode());
        assertEquals("2", first.getResponse().getHeaders().getFirst("Retry-After"));
        assertTrue(business.get() == false, "配额拒绝时不应进入转发链");

        // 并发位为 1：若第一次没释放，这次会被本地 503 而不是继续走到配额判定。
        AtomicReference<QuotaDecision> seen = new AtomicReference<>();
        GovernedGlobalFilter second = filter((r, s) -> {
            seen.set(new QuotaDecision.Allowed(1));
            return Mono.just(new QuotaDecision.Allowed(1));
        }, true);
        second.filter(exchange("alice", "sms-route"), passThrough()).block();
        assertNotNull(seen.get(), "第二次请求必须真正走到配额门面");
    }

    @Test
    void missingSubjectIsRejected() {
        GovernedGlobalFilter filter = filter((r, s) -> Mono.just(new QuotaDecision.Allowed(1)), true);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/sms"));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route("sms-route"));
        filter.filter(exchange, passThrough()).block();
        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
    }

    @Test
    void unlistedRouteIsNotGoverned() {
        AtomicBoolean called = new AtomicBoolean();
        GovernedGlobalFilter filter = filter((r, s) -> {
            called.set(true);
            return Mono.just(new QuotaDecision.Allowed(1));
        }, true);
        MockServerWebExchange exchange = exchange("alice", "other-route");
        filter.filter(exchange, passThrough()).block();
        assertTrue(called.get() == false, "未列入 route-resources 的路由不应调用配额门面");
    }

    @Test
    void degradedAdmissionMarksTheResponseWithPolicyName() {
        GovernedGlobalFilter filter = filter((rule, subject) -> Mono.just(
                new QuotaDecision.Degraded("LOCAL_FALLBACK:connection refused")), true);
        MockServerWebExchange exchange = exchange("alice", "sms-route");
        filter.filter(exchange, passThrough()).block();
        assertEquals("LOCAL_FALLBACK", exchange.getResponse().getHeaders().getFirst(QuotaResponseMark.HEADER),
                "降级放行必须让调用方看见，与 Servlet 侧同一头名同一取值规则");
    }

    @Test
    void healthyAdmissionCarriesNoDegradedMark() {
        GovernedGlobalFilter filter = filter((rule, subject) -> Mono.just(new QuotaDecision.Allowed(1)), true);
        MockServerWebExchange exchange = exchange("alice", "sms-route");
        filter.filter(exchange, passThrough()).block();
        assertEquals(null, exchange.getResponse().getHeaders().getFirst(QuotaResponseMark.HEADER),
                "正常放行不能带降级标记，否则监控会把健康流量也算成降级");
    }

    private GovernedGlobalFilter filter(com.yakim.middleware.resilio.webflux.ReactiveSharedQuotaGate gate,
                                        boolean failOnMissingSubject) {
        return new GovernedGlobalFilter(source(), false, Map.of("sms-route", "route:sms"),
                new SharedQuotaBinding(SharedQuotaRuleSource.of(Map.of("route:sms", RULE)), gate,
                        new HeaderReactiveSubjectResolver(HEADER), failOnMissingSubject));
    }

    private GovernancePolicySource source() {
        return new GovernancePolicySource() {
            @Override
            public Optional<Admission> acquire(String resourceKey) {
                return Optional.of(guard.tryAcquire());
            }

            @Override
            public Optional<String> policyId(String resourceKey) {
                return Optional.of("p1");
            }
        };
    }

    private static MockServerWebExchange exchange(String subject, String routeId) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/sms").header(HEADER, subject));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route(routeId));
        return exchange;
    }

    private static Route route(String id) {
        return Route.async().id(id).uri(URI.create("http://upstream")).predicate(exchange -> true).build();
    }

    private static GatewayFilterChain passThrough() {
        return exchange -> Mono.empty();
    }
}
