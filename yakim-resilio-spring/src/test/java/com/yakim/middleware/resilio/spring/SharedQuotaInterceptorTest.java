package com.yakim.middleware.resilio.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.RejectionCode;
import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaGate;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

class SharedQuotaInterceptorTest {
    private static final String HEADER = "X-Resilio-Subject";
    private static final SharedQuotaRule RULE = new SharedQuotaRule(
            new SharedQuotaRef("prod", "login", "sms-code"), QuotaFailurePolicy.FAIL_CLOSED);
    private static final SharedQuotaRuleSource RULES =
            SharedQuotaRuleSource.of(Map.of("login:sms", RULE));

    @Test
    void requestWithoutRuleIsNotInterceptedAndGateIsNeverCalled() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), SharedQuotaRuleSource.empty());
        assertTrue(handler(probe).preHandle(request(HEADER, "alice"), new MockHttpServletResponse(), smsHandler()));
        assertEquals(0, probe.calls.get(), "未配置规则时不应调用权威判定");
    }

    @Test
    void resourceOutsideGovernedScopeSkipsSharedQuota() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        assertTrue(handler(probe).preHandle(request(HEADER, "alice"), new MockHttpServletResponse(), new Object()));
        assertEquals(0, probe.calls.get());
    }

    @Test
    void admittedRequestPassesAndSubjectComesFromConfiguredHeader() {
        Probe probe = new Probe(new QuotaDecision.Allowed(3), RULES);
        assertTrue(handler(probe).preHandle(request(HEADER, "alice"), new MockHttpServletResponse(), smsHandler()));
        assertEquals(1, probe.calls.get());
        assertEquals("alice", probe.subject.get());
        assertSame(RULE, probe.rule.get(), "门面必须收到命中的整条规则，而不是只有 ref");
    }

    @Test
    void degradedRequestPassesAndMarksTheResponse() {
        Probe probe = new Probe(new QuotaDecision.Degraded("LOCAL_FALLBACK:connection refused"), RULES);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(handler(probe).preHandle(request(HEADER, "alice"), response, smsHandler()));
        assertEquals("LOCAL_FALLBACK", response.getHeader(SharedQuotaInterceptor.DEGRADED_HEADER),
                "降级放行必须让调用方看见——值是稳定策略名，不含内部细节");
    }

    @Test
    void degradedReasonWithoutPolicyPrefixFallsBackToGenericMark() {
        Probe probe = new Probe(new QuotaDecision.Degraded("custom"), RULES);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(handler(probe).preHandle(request(HEADER, "alice"), response, smsHandler()));
        assertEquals("DEGRADED", response.getHeader(SharedQuotaInterceptor.DEGRADED_HEADER));
    }

    @Test
    void healthyAdmissionCarriesNoDegradedHeader() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(handler(probe).preHandle(request(HEADER, "alice"), response, smsHandler()));
        assertEquals(null, response.getHeader(SharedQuotaInterceptor.DEGRADED_HEADER),
                "正常放行不能带降级标记，否则监控会把健康流量也算成降级");
    }

    @Test
    void limitedRejectionIsRateLimitedWithRetryAdvice() {
        Probe probe = new Probe(new QuotaDecision.Limited(2_400_000_000L), RULES);
        GovernedRejectionException failure = assertThrows(GovernedRejectionException.class,
                () -> handler(probe).preHandle(request(HEADER, "alice"), new MockHttpServletResponse(), smsHandler()));
        assertEquals(RejectionCode.RATE_LIMITED, failure.code());
        assertEquals(3, failure.retryAfterSeconds(), "向上取整到秒");
        assertEquals(429, failure.code().httpStatus());
    }

    @Test
    void authorityUnavailableIsDistinctFromQuotaExhausted() {
        Probe probe = new Probe(new QuotaDecision.Rejected("SHARED_QUOTA_UNAVAILABLE"), RULES);
        GovernedRejectionException failure = assertThrows(GovernedRejectionException.class,
                () -> handler(probe).preHandle(request(HEADER, "alice"), new MockHttpServletResponse(), smsHandler()));
        assertEquals(RejectionCode.SHARED_QUOTA_UNAVAILABLE, failure.code());
        assertEquals(503, failure.code().httpStatus());
        assertEquals(0, failure.retryAfterSeconds(), "权威不可用时不给出伪造的重试建议");
    }

    @Test
    void missingSubjectIsRejectedInsteadOfFallingBackToAnonymous() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        GovernedRejectionException failure = assertThrows(GovernedRejectionException.class,
                () -> handler(probe).preHandle(request(HEADER, null), new MockHttpServletResponse(), smsHandler()));
        assertEquals(RejectionCode.SUBJECT_MISSING, failure.code());
        assertEquals(0, probe.calls.get(), "没有主体就不该拿它去查权威");
    }

    @Test
    void blankSubjectIsTreatedAsMissing() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        assertThrows(GovernedRejectionException.class,
                () -> handler(probe).preHandle(request(HEADER, "  "), new MockHttpServletResponse(), smsHandler()));
    }

    @Test
    void missingSubjectCanBeRelaxedExplicitly() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        SharedQuotaInterceptor relaxed = new SharedQuotaInterceptor(
                new GovernedResources(Map.of()), RULES, probe, new HeaderSubjectResolver(HEADER), false);
        assertTrue(relaxed.preHandle(request(HEADER, null), new MockHttpServletResponse(), smsHandler()));
        assertEquals(0, probe.calls.get());
    }

    @Test
    void routeTemplateMappingAlsoTriggersTheGate() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        SharedQuotaInterceptor interceptor = new SharedQuotaInterceptor(
                new GovernedResources(Map.of("/api/sms", "login:sms")), RULES, probe,
                new HeaderSubjectResolver(HEADER), true);
        MockHttpServletRequest request = request(HEADER, "alice");
        request.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/sms");
        // 无注解时按路由模板命中，与本地准入使用同一套解析规则。
        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
        assertEquals(1, probe.calls.get());
    }

    @Test
    void rawUriIsNeverUsedAsResourceKey() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        SharedQuotaInterceptor interceptor = new SharedQuotaInterceptor(
                new GovernedResources(Map.of("/api/sms", "login:sms")), RULES, probe,
                new HeaderSubjectResolver(HEADER), true);
        MockHttpServletRequest request = request(HEADER, "alice");
        request.setRequestURI("/api/sms");
        // 未设置 BEST_MATCHING_PATTERN_ATTRIBUTE：不能退化成用原始 URI 匹配。
        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
        assertEquals(0, probe.calls.get());
    }

    @Test
    void subjectHeaderIsConfigurable() {
        Probe probe = new Probe(new QuotaDecision.Allowed(1), RULES);
        SharedQuotaInterceptor interceptor = new SharedQuotaInterceptor(
                new GovernedResources(Map.of()), RULES, probe, new HeaderSubjectResolver("X-Tenant"), true);
        interceptor.preHandle(request("X-Tenant", "t-1"), new MockHttpServletResponse(), smsHandler());
        assertEquals("t-1", probe.subject.get());
    }

    private static SharedQuotaInterceptor handler(Probe probe) {
        return new SharedQuotaInterceptor(new GovernedResources(Map.of()), probe.rules, probe,
                new HeaderSubjectResolver(HEADER), true);
    }

    private static MockHttpServletRequest request(String header, String value) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/sms");
        if (value != null) request.addHeader(header, value);
        return request;
    }

    private static HandlerMethod smsHandler() {
        try {
            return new HandlerMethod(new SampleController(), SampleController.class.getDeclaredMethod("sms"));
        } catch (NoSuchMethodException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** 记录门面收到的参数，并返回预设判定。 */
    private static final class Probe implements SharedQuotaGate {
        private final QuotaDecision decision;
        private final SharedQuotaRuleSource rules;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicReference<String> subject = new AtomicReference<>();
        private final AtomicReference<SharedQuotaRule> rule = new AtomicReference<>();

        private Probe(QuotaDecision decision, SharedQuotaRuleSource rules) {
            this.decision = decision;
            this.rules = rules;
        }

        @Override
        public QuotaDecision decide(SharedQuotaRule received, String receivedSubject) {
            calls.incrementAndGet();
            rule.set(received);
            subject.set(receivedSubject);
            return decision;
        }
    }

    static final class SampleController {
        @Governed(resource = "login:sms")
        public void sms() {
        }
    }
}
