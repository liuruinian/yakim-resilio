package com.yakim.middleware.resilio.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.RateLimit;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class SharedQuotaFailureHandlerTest {
    private static final SharedQuotaKeys KEYS =
            new SharedQuotaKeys("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final SharedQuotaRef REF = new SharedQuotaRef("prod", "login", "sms-code");
    private static final RateLimit FALLBACK = new RateLimit(1, Duration.ofSeconds(1), 1);
    private static final RuntimeException REDIS_DOWN = new IllegalStateException("connection refused");

    @Test
    void failClosedNeverAdmitsWhenAuthorityIsDown() {
        var handler = new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.FAIL_CLOSED, null);
        QuotaDecision decision = handler.handle(REF, "13800000000", REDIS_DOWN);
        assertInstanceOf(QuotaDecision.Rejected.class, decision);
        assertEquals("SHARED_QUOTA_UNAVAILABLE", ((QuotaDecision.Rejected) decision).reason());
    }

    @Test
    void failOpenAdmitsButKeepsTheReasonVisible() {
        var handler = new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.FAIL_OPEN, null);
        QuotaDecision decision = handler.handle(REF, "13800000000", REDIS_DOWN);
        assertInstanceOf(QuotaDecision.Degraded.class, decision);
        assertTrue(((QuotaDecision.Degraded) decision).reason().startsWith("FAIL_OPEN:"));
        assertTrue(decision.admitted());
    }

    @Test
    void localFallbackRequiresAnExplicitPerInstanceRate() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.LOCAL_FALLBACK, null));
        assertTrue(failure.getMessage().contains("保底速率"));
    }

    @Test
    void localFallbackAdmitsUpToItsOwnBurstThenThrottles() {
        AtomicLong now = new AtomicLong(1_000);
        NanoClock clock = now::get;
        var handler = new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.LOCAL_FALLBACK,
                ref -> FALLBACK, clock, 100);

        assertInstanceOf(QuotaDecision.Degraded.class, handler.handle(REF, "13800000000", REDIS_DOWN));
        QuotaDecision second = handler.handle(REF, "13800000000", REDIS_DOWN);
        QuotaDecision.Limited limited = assertInstanceOf(QuotaDecision.Limited.class, second);
        assertTrue(limited.retryAfterNanos() > 0);
        assertEquals(1, handler.fallbackSubjects());
    }

    @Test
    void localFallbackIsIndependentPerSubject() {
        var handler = new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.LOCAL_FALLBACK,
                ref -> FALLBACK, () -> 1_000, 100);
        assertInstanceOf(QuotaDecision.Degraded.class, handler.handle(REF, "alice", REDIS_DOWN));
        assertInstanceOf(QuotaDecision.Degraded.class, handler.handle(REF, "bob", REDIS_DOWN));
        assertEquals(2, handler.fallbackSubjects());
    }

    @Test
    void localFallbackRejectsNewSubjectsOnceCapacityIsReached() {
        Function<SharedQuotaRef, RateLimit> rate = ref -> FALLBACK;
        var handler = new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.LOCAL_FALLBACK,
                rate, () -> 1_000, 1);
        assertInstanceOf(QuotaDecision.Degraded.class, handler.handle(REF, "alice", REDIS_DOWN));
        QuotaDecision decision = handler.handle(REF, "carol", REDIS_DOWN);
        assertEquals("LOCAL_FALLBACK_CAPACITY_EXHAUSTED", ((QuotaDecision.Rejected) decision).reason());
    }

    @Test
    void missingFallbackRateRejectsInsteadOfAdmitting() {
        var handler = new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.LOCAL_FALLBACK,
                ref -> null, () -> 1_000, 100);
        QuotaDecision decision = handler.handle(REF, "alice", REDIS_DOWN);
        assertEquals("LOCAL_FALLBACK_NOT_CONFIGURED", ((QuotaDecision.Rejected) decision).reason());
    }

    @Test
    void policyMustBeDeclaredExplicitly() {
        assertThrows(IllegalArgumentException.class,
                () -> new SharedQuotaFailureHandler(KEYS, null, null));
    }
}
