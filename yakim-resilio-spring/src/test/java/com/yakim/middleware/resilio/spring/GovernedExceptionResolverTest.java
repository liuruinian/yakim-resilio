package com.yakim.middleware.resilio.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.yakim.middleware.resilio.adapter.AdmissionResults;
import com.yakim.middleware.resilio.adapter.RejectionCode;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.Outcome;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class GovernedExceptionResolverTest {
    private final GovernedExceptionResolver resolver = new GovernedExceptionResolver();

    @Test
    void rateRejectionWritesBoundedJsonWithRetryAfter() throws Exception {
        var response = new MockHttpServletResponse();
        resolver.resolveException(new MockHttpServletRequest(), response, null,
                new GovernedRejectionException(RejectionCode.RATE_LIMITED, 1_500_000_000L));
        assertEquals(429, response.getStatus());
        assertEquals("2", response.getHeader("Retry-After"));
        assertEquals("application/json;charset=UTF-8", response.getContentType());
        assertEquals("{\"error\":\"RATE_LIMITED\",\"retryAfterSeconds\":2}", response.getContentAsString());
    }

    @Test
    void capacityRejectionUses503WithoutRetryAfterWhenNoAdvice() throws Exception {
        var response = new MockHttpServletResponse();
        resolver.resolveException(new MockHttpServletRequest(), response, null,
                new GovernedRejectionException(RejectionCode.NO_POLICY, 0));
        assertEquals(503, response.getStatus());
        assertNull(response.getHeader("Retry-After"));
        assertEquals("{\"error\":\"NO_POLICY\"}", response.getContentAsString());
    }

    @Test
    void foreignExceptionIsLeftToHostResolvers() {
        assertNull(resolver.resolveException(new MockHttpServletRequest(), new MockHttpServletResponse(),
                null, new IllegalStateException("宿主异常")));
    }

    @Test
    void rejectionCarriesNoStackAndMapsCoreReasons() {
        var rejection = GovernedRejectionException.of(new Admission.Rejected(Admission.Reason.CIRCUIT_OPEN, "policy", 3));
        assertEquals(RejectionCode.CIRCUIT_OPEN, rejection.code());
        assertEquals(3, rejection.retryAfterNanos());
        assertEquals(0, rejection.getStackTrace().length);
        assertEquals("CIRCUIT_OPEN", rejection.getMessage());
    }

    @Test
    void outcomeClassificationSeparatesClientAndServerErrors() {
        assertEquals(Outcome.SUCCESS, AdmissionResults.classify(200, null));
        assertEquals(Outcome.SUCCESS, AdmissionResults.classify(302, null));
        assertEquals(Outcome.CANCELLED, AdmissionResults.classify(404, null));
        assertEquals(Outcome.CANCELLED, AdmissionResults.classify(429, null));
        assertEquals(Outcome.FAILURE, AdmissionResults.classify(500, null));
        assertEquals(Outcome.FAILURE, AdmissionResults.classify(200, new IllegalStateException("业务失败")));
    }
}
