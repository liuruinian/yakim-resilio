package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaEvents;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.redis.ReactiveSharedQuotaStore;
import com.yakim.middleware.resilio.redis.RuleBasedReactiveSharedQuotaGate;
import com.yakim.middleware.resilio.redis.SharedQuotaKeys;
import com.yakim.middleware.resilio.webflux.HeaderReactiveSubjectResolver;
import com.yakim.middleware.resilio.webflux.ReactiveSharedQuotaGate;
import com.yakim.middleware.resilio.webflux.ReactiveSubjectResolver;
import com.yakim.middleware.resilio.webflux.SharedQuotaBinding;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

/**
 * 响应式侧的主体级共享配额装配。默认关闭，必须显式开启。
 * <p>
 * 与 Servlet 侧的关键区别：这里只能产出 {@link ReactiveSharedQuotaGate}，
 * 底层必须是响应式 Redis 客户端。任何在 event loop 上 block 的实现在这里都是错误接法。
 */
@AutoConfiguration(after = ResilioPolicySourceAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnProperty(prefix = "resilio.spring.shared-quota", name = "enabled", havingValue = "true")
public class ResilioReactiveSharedQuotaAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public SharedQuotaRuleSource resilioReactiveSharedQuotaRuleSource(ResilioSpringProperties properties) {
        return properties.getSharedQuota().toRuleSource();
    }

    @Bean
    @ConditionalOnMissingBean
    public ReactiveSubjectResolver resilioReactiveSubjectResolver(ResilioSpringProperties properties) {
        return new HeaderReactiveSubjectResolver(properties.getSharedQuota().getSubjectHeader());
    }

    /**
     * 降级放行事件的 Micrometer 桥接，与 Servlet 侧同规则。
     * 宿主没有 MeterRegistry 时这个 bean 不存在，判定路径退化为 none()。
     */
    @Bean
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    @ConditionalOnBean(io.micrometer.core.instrument.MeterRegistry.class)
    @ConditionalOnMissingBean
    public SharedQuotaEvents resilioReactiveSharedQuotaEvents(io.micrometer.core.instrument.MeterRegistry registry) {
        return (ref, policy) -> registry.counter("resilio.shared.quota.degraded",
                "quota", ref.quotaId(), "policy", policy.name()).increment();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.data.redis.core.ReactiveStringRedisTemplate")
    @ConditionalOnMissingBean(ReactiveSharedQuotaGate.class)
    public ReactiveSharedQuotaGate resilioReactiveSharedQuotaGate(
            ReactiveStringRedisTemplate redisTemplate,
            @Value("${resilio.shared-quota.subject-secret}") String subjectSecret,
            ObjectProvider<SharedQuotaEvents> events) {
        SharedQuotaKeys keys = SharedQuotaKeys.ofBase64Secret(subjectSecret);
        // 按规则自带的故障策略分派；降级是纯本地计算，不会在 event loop 上阻塞。
        RuleBasedReactiveSharedQuotaGate gate = new RuleBasedReactiveSharedQuotaGate(keys,
                new ReactiveSharedQuotaStore(redisTemplate), null,
                events.getIfAvailable(SharedQuotaEvents::none));
        return gate::decide;
    }

    @Bean
    @ConditionalOnMissingBean
    public SharedQuotaBinding resilioReactiveSharedQuotaBinding(SharedQuotaRuleSource rules,
                                                                ReactiveSharedQuotaGate gate,
                                                                ReactiveSubjectResolver subjects,
                                                                ResilioSpringProperties properties) {
        return new SharedQuotaBinding(rules, gate, subjects, properties.getSharedQuota().isFailOnMissingSubject());
    }
}
