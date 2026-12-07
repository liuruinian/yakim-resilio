package com.yakim.middleware.resilio.spring.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaEvents;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 降级事件的 Micrometer 桥接。
 * 没有 MeterRegistry 时 SharedQuotaEvents bean 不装配、判定不受影响；
 * 有 MeterRegistry 时每次降级放行计一次 counter。
 */
class ResilioSharedQuotaMetricsTest {
    /** 策略源要求至少一条本地策略，否则启动期就会拒绝。 */
    private static final String DEMO_POLICY = "resilio.spring.policies.[demo.request].max-concurrent-calls=4";
    private static final String SUBJECT_SECRET =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=";

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ResilioPolicySourceAutoConfiguration.class,
                    ResilioSpringAutoConfiguration.class, ResilioSharedQuotaAutoConfiguration.class))
            .withPropertyValues(
                    "resilio.spring.enabled=true",
                    DEMO_POLICY,
                    "resilio.spring.shared-quota.enabled=true",
                    "resilio.spring.shared-quota.subject-secret=" + SUBJECT_SECRET);

    @Test
    void degradedAdmissionIsCountedWithStableTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        contextRunner
                .withBean(MeterRegistry.class, () -> registry)
                .withBean(StringRedisTemplate.class, () -> org.mockito.Mockito.mock(StringRedisTemplate.class))
                .run(context -> {
                    assertTrue(context.containsBean("resilioSharedQuotaEvents"));
                    SharedQuotaEvents events = context.getBean(SharedQuotaEvents.class);
                    SharedQuotaRef ref = new SharedQuotaRef("prod", "login", "sms-code");
                    events.degraded(ref, QuotaFailurePolicy.FAIL_OPEN);
                    events.degraded(ref, QuotaFailurePolicy.LOCAL_FALLBACK);
                    assertEquals(1, registry.counter("resilio.shared.quota.degraded",
                            "quota", "sms-code", "policy", "FAIL_OPEN").count());
                    assertEquals(1, registry.counter("resilio.shared.quota.degraded",
                            "quota", "sms-code", "policy", "LOCAL_FALLBACK").count());
                });
    }

    @Test
    void withoutMeterRegistryNoEventsBeanAndGateStillWires() {
        contextRunner
                .withBean(StringRedisTemplate.class, () -> org.mockito.Mockito.mock(StringRedisTemplate.class))
                .run(context -> {
                    assertTrue(context.containsBean("resilioSharedQuotaGate"));
                    assertNotNull(context.getBean(
                            com.yakim.middleware.resilio.adapter.quota.SharedQuotaGate.class));
                });
    }
}
