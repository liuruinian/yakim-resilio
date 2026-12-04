package com.yakim.middleware.resilio.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator.PublishOutcome;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

class SharedQuotaGuardTest {
    private static final SharedQuotaKeys KEYS =
            new SharedQuotaKeys("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));
    private static final SharedQuotaRef REF = new SharedQuotaRef("prod", "login", "sms-code");

    @Test
    void allowedAndLimitedPassThroughUntouched() {
        assertEquals(new QuotaDecision.Allowed(7), guard(storeReturning("1:7")).decide(REF, "alice"));
        QuotaDecision limited = guard(storeReturning("0:1500")).decide(REF, "alice");
        assertEquals(1_500_000L, ((QuotaDecision.Limited) limited).retryAfterNanos());
    }

    @Test
    void malformedResultIsTreatedAsUnavailable() {
        var guard = guard(storeReturning("garbage"));
        QuotaDecision decision = guard.decide(REF, "alice");
        assertInstanceOf(QuotaDecision.Rejected.class, decision);
    }

    @Test
    void missingConfigFallsBackToTheDeclaredPolicy() {
        var guard = guard(storeReturning("-1:0"));
        QuotaDecision decision = guard.decide(REF, "alice");
        assertEquals("SHARED_QUOTA_UNAVAILABLE", ((QuotaDecision.Rejected) decision).reason());
    }

    @Test
    void algorithmMismatchIsTreatedAsUnavailable() {
        var guard = guard(storeReturning("-2:0"));
        assertInstanceOf(QuotaDecision.Rejected.class, guard.decide(REF, "alice"));
    }

    @Test
    void redisFailuresAreDegradedButCodingErrorsAreNot() {
        var failing = new SharedQuotaStore() {
            @Override public long[] evaluate(String configKey, String stateKey) {
                throw new QueryTimeoutException("redis timeout");
            }

            @Override public long project(String configKey, long expectedEpoch, SharedQuotaConfig next) {
                throw new QueryTimeoutException("redis timeout");
            }
        };
        assertInstanceOf(QuotaDecision.Rejected.class, guard(failing).decide(REF, "alice"));

        var buggy = new SharedQuotaStore() {
            @Override public long[] evaluate(String configKey, String stateKey) {
                return new long[] {99, 0};
            }

            @Override public long project(String configKey, long expectedEpoch, SharedQuotaConfig next) {
                return 1;
            }
        };
        // 未知返回码是编码缺陷，必须暴露而不是被降级吞掉。
        assertThrows(IllegalStateException.class, () -> guard(buggy).decide(REF, "alice"));
    }

    @Test
    void illegalSubjectIsNotSilentlyDegraded() {
        var guard = guard(storeReturning("1:1"));
        assertThrows(IllegalArgumentException.class, () -> guard.decide(REF, "  "));
    }

    @Test
    void publishMapsEveryProjectionCode() {
        AtomicReference<String> captured = new AtomicReference<>();
        SharedQuotaStore store = new SharedQuotaStore() {
            @Override public long[] evaluate(String configKey, String stateKey) {
                return new long[] {1, 1};
            }

            @Override public long project(String configKey, long expectedEpoch, SharedQuotaConfig next) {
                captured.set(expectedEpoch + "/" + next.epoch());
                return switch ((int) next.epoch()) {
                    case 1 -> 1L;
                    case 2 -> -1L;
                    default -> -2L;
                };
            }
        };
        var guard = guard(store);
        assertEquals(PublishOutcome.APPLIED, guard.publish(REF, config(1), -1));
        assertEquals("-1/1", captured.get());
        assertEquals(PublishOutcome.STALE, guard.publish(REF, config(2), 1));
        assertEquals(PublishOutcome.CONFLICT, guard.publish(REF, config(3), 1));
    }

    private static SharedQuotaConfig config(long epoch) {
        return new SharedQuotaConfig(epoch, 5, 1_000_000, 5, "gcra");
    }

    private static SharedQuotaGuard guard(SharedQuotaStore store) {
        return new SharedQuotaGuard(new SharedQuotaEvaluator(KEYS, store),
                new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.FAIL_CLOSED, null));
    }

    private static SharedQuotaStore storeReturning(String raw) {
        return new SharedQuotaStore() {
            @Override public long[] evaluate(String configKey, String stateKey) {
                return SharedQuotaScripts.parsePair(raw);
            }

            @Override public long project(String configKey, long expectedEpoch, SharedQuotaConfig next) {
                return 1;
            }
        };
    }

    @Test
    void parserRejectsMalformedPayloads() {
        List<String> malformed = List.of("", ":", "1", ":2", "a:b", "1:", "1:2:3x");
        for (String raw : malformed) {
            assertThrows(SharedQuotaUnavailableException.class, () -> SharedQuotaScripts.parsePair(raw), raw);
        }
        assertArrayEquals(new long[] {1, 0}, SharedQuotaScripts.parsePair("1:0"));
    }
}
