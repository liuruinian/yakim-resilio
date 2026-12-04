package com.yakim.middleware.resilio.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;

import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime;
import com.yakim.middleware.resilio.rule.protocol.RuleDocument;
import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.spring.GovernedInterceptor;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaGate;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.spring.SharedQuotaInterceptor;
import com.yakim.middleware.resilio.spring.cloud.circuitbreaker.CircuitBreakerProviderGuard;
import com.yakim.middleware.resilio.spring.cloud.circuitbreaker.ResilioCircuitBreakerFactory;

class ResilioSpringAutoConfigurationTest {
    /** properties 策略源要求至少一条本地策略，否则启动期就会拒绝。 */
    private static final String DEMO_POLICY =
            "resilio.spring.policies.[demo.request].max-concurrent-calls=4";

    @TempDir
    Path temp;

    private final WebApplicationContextRunner web = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ResilioPolicySourceAutoConfiguration.class,
                    ResilioSpringAutoConfiguration.class));

    private final WebApplicationContextRunner quota = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ResilioPolicySourceAutoConfiguration.class,
                    ResilioSpringAutoConfiguration.class, ResilioSharedQuotaAutoConfiguration.class));

    @Test
    void sharedQuotaIsOffByDefault() {
        quota.run(context -> assertThat(context).doesNotHaveBean(SharedQuotaInterceptor.class));
    }

    @Test
    void enablingSharedQuotaWithoutAnyGateFailsStartupInsteadOfAllowingEverything() {
        // 开启却拿不到 gate：宁可启动失败，也不能静默放行后仍对外声称“已受共享配额保护”。
        quota.withPropertyValues("resilio.spring.enabled=true", "resilio.spring.shared-quota.enabled=true",
                        DEMO_POLICY)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void userProvidedGateIsWiredWithBoundRules() {
        quota.withPropertyValues(
                        "resilio.spring.enabled=true",
                        "resilio.spring.shared-quota.enabled=true",
                        DEMO_POLICY,
                        "resilio.spring.shared-quota.rules[0].resource=login:sms",
                        "resilio.spring.shared-quota.rules[0].environment=prod",
                        "resilio.spring.shared-quota.rules[0].domain=login",
                        "resilio.spring.shared-quota.rules[0].quota-id=sms-code",
                        "resilio.spring.shared-quota.rules[0].failure-policy=FAIL_CLOSED")
                .withBean(SharedQuotaGate.class, () -> SharedQuotaGate.passthrough())
                .run(context -> {
                    assertThat(context).hasSingleBean(SharedQuotaInterceptor.class);
                    SharedQuotaRuleSource rules = context.getBean(SharedQuotaRuleSource.class);
                    assertThat(rules.ruleFor("login:sms")).isPresent();
                    assertThat(rules.ruleFor("login:sms").orElseThrow().ref().quotaId()).isEqualTo("sms-code");
                    assertThat(rules.ruleFor("other")).isEmpty();
                });
    }

    @Test
    void ruleWithoutFailurePolicyFailsStartup() {
        quota.withPropertyValues(
                        "resilio.spring.enabled=true",
                        "resilio.spring.shared-quota.enabled=true",
                        DEMO_POLICY,
                        "resilio.spring.shared-quota.rules[0].resource=login:sms",
                        "resilio.spring.shared-quota.rules[0].environment=prod",
                        "resilio.spring.shared-quota.rules[0].domain=login",
                        "resilio.spring.shared-quota.rules[0].quota-id=sms-code")
                .withBean(SharedQuotaGate.class, () -> SharedQuotaGate.passthrough())
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void disabledByDefaultRegistersNothing() {
        web.run(context -> {
            assertThat(context).doesNotHaveBean(GovernedInterceptor.class);
            assertThat(context).doesNotHaveBean(GovernancePolicySource.class);
        });
    }

    @Test
    void explicitToggleAndPropertiesSourceAssembleMvcAdapter() {
        web.withPropertyValues(
                        "resilio.spring.enabled=true",
                        "resilio.spring.policies.[demo.request].policy-id=demo-policy",
                        "resilio.spring.policies.[demo.request].max-concurrent-calls=4",
                        "resilio.spring.policies.[demo.request].rate-rules[0].policy-id=rate",
                        "resilio.spring.policies.[demo.request].rate-rules[0].permits=10",
                        "resilio.spring.policies.[demo.request].rate-rules[0].period=1s",
                        "resilio.spring.policies.[demo.request].rate-rules[0].burst=5",
                        "resilio.spring.policies.[demo.request].circuit.min-calls=5")
                .run(context -> {
                    assertThat(context).hasSingleBean(GovernedInterceptor.class);
                    assertThat(context).hasSingleBean(WebMvcConfigurer.class);
                    var source = context.getBean(GovernancePolicySource.class);
                    assertThat(source.policyId("demo.request")).contains("demo-policy");
                    assertThat(source.acquire("unknown.resource")).isEmpty();
                    // 每次 acquire 都会消耗额度，这里只验证来源可用且有策略。
                    assertThat(source.acquire("demo.request")).isPresent();
                });
    }

    @Test
    void mvcAdapterCanBeOptedOutWithoutDisablingPolicySource() {
        web.withPropertyValues(
                        "resilio.spring.enabled=true",
                        "resilio.spring.mvc.enabled=false",
                        "resilio.spring.policies.[demo.request].max-concurrent-calls=2")
                .run(context -> {
                    assertThat(context).hasSingleBean(GovernedInterceptor.class);
                    assertThat(context).doesNotHaveBean(WebMvcConfigurer.class);
                });
    }

    @Test
    void missingOrInvalidPolicyFailsFast() {
        web.withPropertyValues("resilio.spring.enabled=true")
                .run(context -> assertThat(context).hasFailed());
        web.withPropertyValues("resilio.spring.enabled=true",
                        "resilio.spring.policies.[demo.request].max-concurrent-calls=0")
                .run(context -> assertThat(context).hasFailed());
        web.withPropertyValues("resilio.spring.enabled=true",
                        "resilio.spring.policies.[demo.request].rate-rules[0].policy-id=rate",
                        "resilio.spring.policies.[demo.request].rate-rules[0].permits=0")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void signedSnapshotSourceRequiresRuntime() {
        web.withPropertyValues("resilio.spring.enabled=true", "resilio.spring.policy-source=signed-snapshot")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void signedSnapshotSourceAssemblesAndExposesSnapshotResources() throws Exception {
        var runtime = new SignedPolicyRuntime(new RuleDocument.Scope("local", "integration", "demo-local"),
                java.util.Map.of("k", java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic()),
                temp.resolve("last-good.json"), 0, NanoClock.system());
        web.withBean(SignedPolicyRuntime.class, () -> runtime)
                .withPropertyValues("resilio.spring.enabled=true", "resilio.spring.policy-source=signed-snapshot")
                .run(context -> {
                    assertThat(context).hasSingleBean(GovernancePolicySource.class);
                    var source = context.getBean(GovernancePolicySource.class);
                    assertThat(source.revision()).isEqualTo(-1);
                    // 尚无已验签快照：不得静默放行。
                    assertThat(source.acquire("demo.request")).isEmpty();
                });
    }

    @Test
    void circuitBreakerAutoConfigIsOptIn() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ResilioCircuitBreakerAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).doesNotHaveBean(CircuitBreakerFactory.class);
                    assertThat(context).doesNotHaveBean(ReactiveCircuitBreakerFactory.class);
                });
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ResilioCircuitBreakerAutoConfiguration.class))
                .withPropertyValues("resilio.spring.circuitbreaker.enabled=true")
                .run(context -> {
                    assertThat(context).hasSingleBean(CircuitBreakerFactory.class);
                    assertThat(context).hasSingleBean(ReactiveCircuitBreakerFactory.class);
                    assertThat(context).hasSingleBean(CircuitBreakerProviderGuard.class);
                });
    }

    @Test
    void concurrentProviderMakesStartupFailInsteadOfPickingOneByBeanOrder() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ResilioCircuitBreakerAutoConfiguration.class))
                .withPropertyValues("resilio.spring.circuitbreaker.enabled=true")
                .withBean("resilience4jCircuitBreakerFactory", CircuitBreakerFactory.class,
                        ResilioCircuitBreakerFactory::new)
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void onlyServletApplicationsAreConfigured() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ResilioPolicySourceAutoConfiguration.class,
                        ResilioSpringAutoConfiguration.class))
                .withPropertyValues("resilio.spring.enabled=true",
                        "resilio.spring.policies.[demo.request].max-concurrent-calls=2")
                .run(context -> assertThat(context).doesNotHaveBean(GovernedInterceptor.class));
        // WebFlux 与 Gateway 走各自的自动装配，这里确认 Servlet 装配只在 SERVLET 应用生效。
        var condition = ResilioSpringAutoConfiguration.class.getAnnotation(ConditionalOnWebApplication.class);
        assertThat(condition).isNotNull();
        assertThat(condition.type()).isEqualTo(ConditionalOnWebApplication.Type.SERVLET);
    }
}
