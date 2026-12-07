package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaEvents;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaGate;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.redis.RedisSharedQuotaStore;
import com.yakim.middleware.resilio.redis.RuleBasedSharedQuotaGate;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator;
import com.yakim.middleware.resilio.redis.SharedQuotaKeys;
import com.yakim.middleware.resilio.spring.GovernedResources;
import com.yakim.middleware.resilio.spring.HeaderSubjectResolver;
import com.yakim.middleware.resilio.spring.SharedQuotaInterceptor;
import com.yakim.middleware.resilio.spring.SubjectResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 共享配额的 Servlet 装配。默认关闭，必须显式开启。
 * <p>
 * 刻意不给 {@link SharedQuotaGate} 设「找不到就放行」的兜底：开启共享配额却拿不到 gate 时
 * 直接启动失败，否则线上会以为受着保护、实际全放行。
 */
@AutoConfiguration(after = ResilioSpringAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "resilio.spring.shared-quota", name = "enabled", havingValue = "true")
public class ResilioSharedQuotaAutoConfiguration {
    /** 排在本地准入之后：本地已拒绝的请求不应再消耗全局额度。 */
    private static final int SHARED_QUOTA_ORDER = 10;

    @Bean
    @ConditionalOnMissingBean
    public SharedQuotaRuleSource resilioSharedQuotaRuleSource(ResilioSpringProperties properties) {
        return properties.getSharedQuota().toRuleSource();
    }

    @Bean
    @ConditionalOnMissingBean
    public SubjectResolver resilioSubjectResolver(ResilioSpringProperties properties) {
        return new HeaderSubjectResolver(properties.getSharedQuota().getSubjectHeader());
    }

    /**
     * 降级放行事件的 Micrometer 桥接。宿主没有 MeterRegistry 时这个 bean 不存在，
     * 判定路径退化为 SharedQuotaEvents.none()——事件是观测增强，不是判定前提。
     */
    @Bean
    @ConditionalOnClass(name = "io.micrometer.core.instrument.MeterRegistry")
    @ConditionalOnBean(io.micrometer.core.instrument.MeterRegistry.class)
    @ConditionalOnMissingBean
    public SharedQuotaEvents resilioSharedQuotaEvents(io.micrometer.core.instrument.MeterRegistry registry) {
        return (ref, policy) -> registry.counter("resilio.shared.quota.degraded",
                "quota", ref.quotaId(), "policy", policy.name()).increment();
    }

    @Bean
    @ConditionalOnClass(name = "org.springframework.data.redis.core.StringRedisTemplate")
    @ConditionalOnMissingBean(SharedQuotaGate.class)
    public SharedQuotaGate resilioSharedQuotaGate(StringRedisTemplate redisTemplate,
                                                  ResilioSpringProperties properties,
                                                  ObjectProvider<SharedQuotaEvents> events) {
        ResilioSpringProperties.SharedQuota quota = properties.getSharedQuota();
        SharedQuotaKeys keys = SharedQuotaKeys.ofBase64Secret(quota.getSubjectSecret());
        SharedQuotaEvaluator evaluator = new SharedQuotaEvaluator(keys, new RedisSharedQuotaStore(redisTemplate));
        return new RuleBasedSharedQuotaGate(evaluator, keys, ref -> quota.getFallback().toRateLimit(),
                events.getIfAvailable(SharedQuotaEvents::none));
    }

    @Bean
    @ConditionalOnMissingBean
    public SharedQuotaInterceptor resilioSharedQuotaInterceptor(ResilioSpringProperties properties,
                                                                SharedQuotaRuleSource rules,
                                                                SharedQuotaGate gate,
                                                                SubjectResolver subjects) {
        return new SharedQuotaInterceptor(new GovernedResources(properties.getMvc().getRouteResources()),
                rules, gate, subjects, properties.getSharedQuota().isFailOnMissingSubject());
    }

    @Bean
    @ConditionalOnMissingBean(name = "resilioSharedQuotaWebMvcConfigurer")
    public WebMvcConfigurer resilioSharedQuotaWebMvcConfigurer(SharedQuotaInterceptor interceptor) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor).order(SHARED_QUOTA_ORDER);
            }
        };
    }
}
