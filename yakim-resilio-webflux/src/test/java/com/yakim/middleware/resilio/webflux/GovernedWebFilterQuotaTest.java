package com.yakim.middleware.resilio.webflux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.QuotaResponseMark;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.LocalGuard;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.NanoClock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** 主体级共享配额在 WebFlux 链上的行为；重点是拒绝时本地 Lease 必须被释放。 */
class GovernedWebFilterQuotaTest {
    private static final String HEADER = "X-Resilio-Subject";
    private static final SharedQuotaRule RULE = new SharedQuotaRule(
            new SharedQuotaRef("prod", "login", "sms-code"), QuotaFailurePolicy.FAIL_CLOSED);

    private final LocalGuard guard = new LocalGuard(
            new LocalPolicy("login:sms", "p1", 1, List.of(), null), NanoClock.system());

    @Test
    void quotaRejectionReleasesTheLocalLeaseSoConcurrencySlotIsNotLeaked() throws Exception {
        // 本地并发位只有 1：如果配额拒绝后没释放，下一个请求会被 503 而不是继续判定。
        GovernedWebFilter filter = filter(ruleSource(true), decided(new QuotaDecision.Limited(2_000_000_000L)), true);
        MockServerWebExchange first = exchange("alice");
        java.util.concurrent.atomic.AtomicBoolean business = new java.util.concurrent.atomic.AtomicBoolean();
        filter.filter(first, ex -> {
            business.set(true);
            return Mono.empty();
        }).block();

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, first.getResponse().getStatusCode());
        assertEquals("2", first.getResponse().getHeaders().getFirst("Retry-After"), "向上取整到秒");
        assertFalse(business.get(), "配额拒绝时业务链不应被调用");

        // 第二次请求仍能走到配额判定：说明第一次的 Lease 已释放。
        AtomicInteger calls = new AtomicInteger();
        SharedQuotaRuleSource rules = SharedQuotaRuleSource.of(Map.of("login:sms", RULE));
        GovernedWebFilter second = new GovernedWebFilter(source(), false, Map.of("/api/sms", "login:sms"),
                new SharedQuotaBinding(rules, (rule, subject) -> {
                    calls.incrementAndGet();
                    return Mono.just(new QuotaDecision.Allowed(1));
                }, exchange -> Mono.just("alice"), true));
        MockServerWebExchange exchange = exchange("alice");
        second.filter(exchange, passThrough()).block();
        assertEquals(1, calls.get(), "第二次请求必须真正走到配额门面，而不是被本地并发位挡住");
    }

    @Test
    void authorityUnavailableIs503NotRateLimited() {
        GovernedWebFilter filter = filter(ruleSource(true), decided(new QuotaDecision.Rejected("x")), true);
        MockServerWebExchange exchange = exchange("alice");
        filter.filter(exchange, passThrough()).block();
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, exchange.getResponse().getStatusCode());
    }

    @Test
    void degradedAdmissionMarksTheResponseWithPolicyName() {
        GovernedWebFilter filter = filter(ruleSource(true),
                decided(new QuotaDecision.Degraded("FAIL_OPEN:connection refused")), true);
        MockServerWebExchange exchange = exchange("alice");
        filter.filter(exchange, passThrough()).block();
        assertEquals("FAIL_OPEN", exchange.getResponse().getHeaders().getFirst(QuotaResponseMark.HEADER),
                "降级放行必须让调用方看见，与 Servlet 侧同一头名同一取值规则");
    }

    @Test
    void healthyAdmissionCarriesNoDegradedMark() {
        GovernedWebFilter filter = filter(ruleSource(true), decided(new QuotaDecision.Allowed(1)), true);
        MockServerWebExchange exchange = exchange("alice");
        filter.filter(exchange, passThrough()).block();
        assertEquals(null, exchange.getResponse().getHeaders().getFirst(QuotaResponseMark.HEADER),
                "正常放行不能带降级标记，否则监控会把健康流量也算成降级");
    }

    @Test
    void missingSubjectIsRejectedWithoutCallingTheGate() {
        GovernedWebFilter filter = filter(ruleSource(true), decided(new QuotaDecision.Allowed(1)), true);
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/sms"));
        filter.filter(exchange, passThrough()).block();
        assertEquals(HttpStatus.BAD_REQUEST, exchange.getResponse().getStatusCode());
    }

    @Test
    void missingSubjectCanBeRelaxedAndNeverReachesTheGate() {
        AtomicInteger calls = new AtomicInteger();
        SharedQuotaRuleSource rules = SharedQuotaRuleSource.of(Map.of("login:sms", RULE));
        GovernedWebFilter filter = new GovernedWebFilter(source(), false, Map.of("/api/sms", "login:sms"),
                new SharedQuotaBinding(rules, (rule, subject) -> {
                    calls.incrementAndGet();
                    return Mono.just(new QuotaDecision.Allowed(1));
                }, exchange -> Mono.empty(), false));
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/sms"));
        filter.filter(exchange, passThrough()).block();
        assertEquals(0, calls.get(), "没有主体就不该拿它去查权威");
    }

    @Test
    void resourceWithoutRuleSkipsTheGate() {
        AtomicInteger calls = new AtomicInteger();
        GovernedWebFilter filter = new GovernedWebFilter(source(), false, Map.of("/api/sms", "login:sms"),
                new SharedQuotaBinding(SharedQuotaRuleSource.empty(), (rule, subject) -> {
                    calls.incrementAndGet();
                    return Mono.just(new QuotaDecision.Allowed(1));
                }, exchange -> Mono.just("alice"), true));
        assertTrue(chainCalled(filter, exchange("alice")));
        assertEquals(0, calls.get(), "未配置共享规则时不应调用权威判定");
    }

    @Test
    void subjectComesFromConfiguredHeaderAndRuleIsPassedThrough() {
        AtomicReference<String> subject = new AtomicReference<>();
        AtomicReference<SharedQuotaRule> rule = new AtomicReference<>();
        GovernedWebFilter filter = new GovernedWebFilter(source(), false, Map.of("/api/sms", "login:sms"),
                new SharedQuotaBinding(SharedQuotaRuleSource.of(Map.of("login:sms", RULE)), (r, s) -> {
                    rule.set(r);
                    subject.set(s);
                    return Mono.just(new QuotaDecision.Allowed(1));
                }, new HeaderReactiveSubjectResolver(HEADER), true));
        assertTrue(chainCalled(filter, exchange("alice")));
        assertEquals("alice", subject.get());
        assertEquals(RULE, rule.get());
    }

    private GovernedWebFilter filter(SharedQuotaRuleSource rules, ReactiveSharedQuotaGate gate,
                                     boolean failOnMissingSubject) {
        return new GovernedWebFilter(source(), false, Map.of("/api/sms", "login:sms"),
                new SharedQuotaBinding(rules, gate, new HeaderReactiveSubjectResolver(HEADER), failOnMissingSubject));
    }

    private SharedQuotaRuleSource ruleSource(boolean present) {
        return present ? SharedQuotaRuleSource.of(Map.of("login:sms", RULE)) : SharedQuotaRuleSource.empty();
    }

    private static ReactiveSharedQuotaGate decided(QuotaDecision decision) {
        return (rule, subject) -> Mono.just(decision);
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

    private static MockServerWebExchange exchange(String subject) {
        return MockServerWebExchange.from(MockServerHttpRequest.post("/api/sms").header(HEADER, subject));
    }

    private static WebFilterChain passThrough() {
        return exchange -> Mono.empty();
    }

    private boolean chainCalled(GovernedWebFilter filter, MockServerWebExchange exchange) {
        filter.filter(exchange, passThrough()).block();
        assertFalse(exchange.getResponse().getStatusCode() != null
                && exchange.getResponse().getStatusCode().isError(), "本次应被放行");
        return true;
    }
}
