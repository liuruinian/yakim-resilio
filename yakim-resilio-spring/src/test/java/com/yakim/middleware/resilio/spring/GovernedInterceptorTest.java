package com.yakim.middleware.resilio.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.CircuitPolicy;
import com.yakim.middleware.resilio.core.Lease;
import com.yakim.middleware.resilio.core.LocalGuard;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.RateLimit;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class GovernedInterceptorTest {
    private static final String RESOURCE = "demo.request";
    private static final String POLICY = "demo-policy";

    private CountingSource source;
    private LocalGuard guard;

    private static LocalPolicy policy(int maxConcurrent) {
        return new LocalPolicy(RESOURCE, POLICY, maxConcurrent,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1000, Duration.ofSeconds(10), 100))), circuit());
    }

    private static CircuitPolicy circuit() {
        return new CircuitPolicy(CircuitPolicy.WindowType.COUNT, 4, Duration.ZERO, 2, 5_000, 10_000,
                Duration.ofSeconds(60), Duration.ofMillis(100), Duration.ZERO, 2, Duration.ofSeconds(1));
    }

    @BeforeEach
    void setUp() {
        SampleController.calls.set(0);
        guard = new LocalGuard(policy(4), NanoClock.system());
        source = new CountingSource(guard, POLICY);
    }

    private MockMvc mvc(GovernancePolicySource policySource, boolean failClosed, Map<String, String> routes) {
        return MockMvcBuilders.standaloneSetup(new SampleController())
                .addInterceptors(new GovernedInterceptor(policySource, failClosed, routes))
                .setHandlerExceptionResolvers(new GovernedExceptionResolver())
                .build();
    }

    private MockMvc mvc() {
        return mvc(source, true, Map.of());
    }

    @Test
    void allowedRequestRunsBusinessExactlyOnceAndReleases() throws Exception {
        MvcResult allowed = mvc().perform(get("/governed")).andExpect(status().isOk()).andReturn();
        assertEquals("ok", allowed.getResponse().getContentAsString());
        assertEquals(1, SampleController.calls.get());
        assertEquals(1, source.acquires.get());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void rateRejectionReturns429WithRetryAfterAndSkipsBusiness() throws Exception {
        var exhausted = new LocalGuard(new LocalPolicy(RESOURCE, POLICY, 4,
                List.of(new LocalPolicy.RateRule("rate", new RateLimit(1, Duration.ofSeconds(10), 1))), null),
                NanoClock.system());
        var consumed = assertInstanceOf(Admission.Allowed.class, exhausted.tryAcquire()).lease();
        MvcResult rejected = mvc(new CountingSource(exhausted, POLICY), true, Map.of()).perform(get("/governed"))
                .andExpect(status().isTooManyRequests())
                .andReturn();
        assertEquals("10", rejected.getResponse().getHeader("Retry-After"));
        assertEquals("{\"error\":\"RATE_LIMITED\",\"retryAfterSeconds\":10}", rejected.getResponse().getContentAsString());
        assertEquals(0, SampleController.calls.get());
        consumed.close();
        assertEquals(0, exhausted.activeCalls());
    }

    @Test
    void concurrencyRejectionReturnsServiceUnavailable() throws Exception {
        var single = new LocalGuard(new LocalPolicy(RESOURCE, POLICY, 1, List.of(), null), NanoClock.system());
        Lease held = ((Admission.Allowed) single.tryAcquire()).lease();
        try {
            MvcResult rejected = mvc(new CountingSource(single, POLICY), true, Map.of())
                    .perform(get("/governed"))
                    .andExpect(status().isServiceUnavailable())
                    .andReturn();
            assertEquals("{\"error\":\"CONCURRENCY_LIMITED\"}", rejected.getResponse().getContentAsString());
            assertEquals(0, SampleController.calls.get());
            assertEquals(1, single.activeCalls());
        } finally {
            held.close();
        }
        assertEquals(0, guard.activeCalls());
        mvc().perform(get("/governed")).andExpect(status().isOk());
    }

    @Test
    void serverErrorCountsAsFailureAndOpensCircuit() throws Exception {
        MockMvc mvc = mvc();
        for (int i = 0; i < 2; i++) mvc.perform(get("/boom")).andExpect(status().isInternalServerError());
        assertEquals(2, SampleController.calls.get());
        MvcResult rejected = mvc.perform(get("/governed")).andExpect(status().isServiceUnavailable()).andReturn();
        // 熔断等待时间随剩余截止时间变化，只断言稳定原因码。
        assertTrue(rejected.getResponse().getContentAsString().startsWith("{\"error\":\"CIRCUIT_OPEN\""),
                rejected.getResponse().getContentAsString());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void clientErrorDoesNotCountAsFailure() throws Exception {
        MockMvc mvc = mvc();
        for (int i = 0; i < 3; i++) mvc.perform(get("/missing")).andExpect(status().isNotFound());
        // 若 4xx 被记为失败，4 样本中的 2 次失败会使熔断打开。
        mvc.perform(get("/governed")).andExpect(status().isOk());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void businessExceptionPropagatesOnceAndReleasesAdmission() {
        assertThrows(Exception.class, () -> mvc().perform(get("/throws")));
        assertEquals(1, SampleController.calls.get());
        assertEquals(1, source.acquires.get());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void unannotatedEndpointIsNotGoverned() throws Exception {
        mvc().perform(get("/plain")).andExpect(status().isOk());
        assertEquals(0, source.acquires.get());
        assertEquals(1, SampleController.calls.get());
    }

    @Test
    void explicitlyDeclaredButMissingPolicyIsDenied() throws Exception {
        MvcResult rejected = mvc(new CountingSource(null, POLICY), true, Map.of()).perform(get("/governed"))
                .andExpect(status().isServiceUnavailable())
                .andReturn();
        assertEquals("{\"error\":\"NO_POLICY\"}", rejected.getResponse().getContentAsString());
        assertEquals(0, SampleController.calls.get());
    }

    @Test
    void missingPolicyCanBeConfiguredToPassThrough() throws Exception {
        mvc(new CountingSource(null, POLICY), false, Map.of()).perform(get("/governed")).andExpect(status().isOk());
        assertEquals(1, SampleController.calls.get());
    }

    @Test
    void declaredPolicyIdDriftIsRejected() throws Exception {
        MvcResult rejected = mvc(new CountingSource(guard, "another-policy"), true, Map.of())
                .perform(get("/governed"))
                .andExpect(status().isServiceUnavailable())
                .andReturn();
        assertEquals("{\"error\":\"POLICY_MISMATCH\"}", rejected.getResponse().getContentAsString());
        assertEquals(0, SampleController.calls.get());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void routeTemplateMappingGovernsUnannotatedEndpoint() throws Exception {
        mvc(source, true, Map.of("/routed/{id}", RESOURCE)).perform(get("/routed/42")).andExpect(status().isOk());
        assertEquals(1, source.acquires.get());
        assertEquals(0, guard.activeCalls());
    }

    @Test
    void asyncDispatchAcquiresAndCompletesExactlyOnce() throws Exception {
        MockMvc mvc = mvc();
        MvcResult pending = mvc.perform(get("/governed-async")).andExpect(request().asyncStarted()).andReturn();
        // 异步进行中仍占用并发名额；再分派不得重复取额。
        assertEquals(1, guard.activeCalls());
        mvc.perform(asyncDispatch(pending)).andExpect(status().isOk());
        assertEquals(1, source.acquires.get());
        assertEquals(1, SampleController.calls.get());
        assertEquals(0, guard.activeCalls());
    }

    /**
     * 计数包装来源，用于断言准入次数；guard 为空表示该资源没有有效策略。
     */
    static final class CountingSource implements GovernancePolicySource {
        final AtomicInteger acquires = new AtomicInteger();
        private final LocalGuard guard;
        private final String declaredPolicyId;

        CountingSource(LocalGuard guard, String declaredPolicyId) {
            this.guard = guard;
            this.declaredPolicyId = declaredPolicyId;
        }

        @Override
        public Optional<Admission> acquire(String resourceKey) {
            if (guard == null || !RESOURCE.equals(resourceKey)) return Optional.empty();
            acquires.incrementAndGet();
            return Optional.of(guard.tryAcquire());
        }

        @Override
        public Optional<String> policyId(String resourceKey) {
            if (guard == null || !RESOURCE.equals(resourceKey)) return Optional.empty();
            return Optional.of(declaredPolicyId);
        }
    }

    @RestController
    static class SampleController {
        static final AtomicInteger calls = new AtomicInteger();

        @GetMapping("/plain")
        String plain() {
            calls.incrementAndGet();
            return "ok";
        }

        @Governed(resource = RESOURCE, policyId = POLICY)
        @GetMapping("/governed")
        String governed() {
            calls.incrementAndGet();
            return "ok";
        }

        @Governed(resource = RESOURCE, policyId = POLICY)
        @GetMapping("/boom")
        ResponseEntity<String> boom() {
            calls.incrementAndGet();
            return ResponseEntity.status(500).body("boom");
        }

        @Governed(resource = RESOURCE, policyId = POLICY)
        @GetMapping("/missing")
        ResponseEntity<String> missing() {
            calls.incrementAndGet();
            return ResponseEntity.notFound().build();
        }

        @Governed(resource = RESOURCE, policyId = POLICY)
        @GetMapping("/throws")
        String throwsUp() {
            calls.incrementAndGet();
            throw new IllegalStateException("业务失败");
        }

        @GetMapping("/routed/{id}")
        String routed() {
            calls.incrementAndGet();
            return "ok";
        }

        @Governed(resource = RESOURCE, policyId = POLICY)
        @GetMapping("/governed-async")
        Callable<String> async() {
            return () -> {
                calls.incrementAndGet();
                return "ok";
            };
        }
    }
}
