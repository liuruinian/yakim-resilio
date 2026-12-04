package com.yakim.middleware.resilio.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.webflux.GovernedWebFilter;
import com.yakim.middleware.resilio.webflux.ReactiveSharedQuotaGate;
import com.yakim.middleware.resilio.webflux.SharedQuotaBinding;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;

/**
 * 响应式侧共享配额装配。存在的理由：这层 bean 组合一旦错了，
 * 表现是「启动了但主体维度没生效」，比启动失败更难发现。
 */
class ResilioReactiveSharedQuotaConfigurationTest {
    /** properties 策略源要求至少一条本地策略，否则启动期就会拒绝。 */
    private static final String DEMO_POLICY = "resilio.spring.policies.[demo.request].max-concurrent-calls=4";
    private static final String RULE = "resilio.spring.shared-quota.rules[0]";

    private final ReactiveWebApplicationContextRunner reactive = new ReactiveWebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ResilioPolicySourceAutoConfiguration.class,
                    ResilioReactiveAutoConfiguration.class, ResilioReactiveSharedQuotaAutoConfiguration.class));

    @Test
    void offByDefaultBindsNothing() {
        reactive.run(context -> assertThat(context).doesNotHaveBean(SharedQuotaBinding.class));
    }

    @Test
    void enablingWithoutAnyGateFailsStartup() {
        // 开启却拿不到 gate：宁可启动失败，也不能静默放行后仍声称已受保护。
        reactive.withPropertyValues("resilio.spring.enabled=true", DEMO_POLICY,
                        "resilio.spring.shared-quota.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void userProvidedGateIsWiredIntoTheWebFilter() {
        reactive.withPropertyValues("resilio.spring.enabled=true", DEMO_POLICY,
                        "resilio.spring.shared-quota.enabled=true",
                        RULE + ".resource=login:sms",
                        RULE + ".environment=prod",
                        RULE + ".domain=login",
                        RULE + ".quota-id=sms-code",
                        RULE + ".failure-policy=FAIL_CLOSED")
                .withBean(ReactiveSharedQuotaGate.class, ReactiveSharedQuotaGate::passthrough)
                .run(context -> {
                    assertThat(context).hasSingleBean(SharedQuotaBinding.class);
                    assertThat(context).hasSingleBean(GovernedWebFilter.class);
                    SharedQuotaRuleSource rules = context.getBean(SharedQuotaRuleSource.class);
                    assertThat(rules.ruleFor("login:sms")).isPresent();
                    assertThat(rules.ruleFor("login:sms").orElseThrow().ref().quotaId()).isEqualTo("sms-code");
                });
    }

    @Test
    void ruleWithoutFailurePolicyFailsStartup() {
        reactive.withPropertyValues("resilio.spring.enabled=true", DEMO_POLICY,
                        "resilio.spring.shared-quota.enabled=true",
                        RULE + ".resource=login:sms",
                        RULE + ".environment=prod",
                        RULE + ".domain=login",
                        RULE + ".quota-id=sms-code")
                .withBean(ReactiveSharedQuotaGate.class, ReactiveSharedQuotaGate::passthrough)
                .run(context -> assertThat(context).hasFailed());
    }
}
