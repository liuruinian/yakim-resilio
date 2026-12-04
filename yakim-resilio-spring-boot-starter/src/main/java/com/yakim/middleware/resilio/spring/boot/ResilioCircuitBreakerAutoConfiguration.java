package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.spring.cloud.circuitbreaker.CircuitBreakerProviderGuard;
import com.yakim.middleware.resilio.spring.cloud.circuitbreaker.ResilioCircuitBreakerFactory;
import com.yakim.middleware.resilio.spring.cloud.circuitbreaker.ResilioReactiveCircuitBreakerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Spring Cloud CircuitBreaker 装配；默认关闭，需 {@code resilio.spring.circuitbreaker.enabled=true}。
 * <p>
 * 这里刻意不加 {@code @ConditionalOnMissingBean}：若容器内已有其他 provider（例如 Resilience4j），
 * 两个工厂会同时存在，由 {@link CircuitBreakerProviderGuard} 在启动期直接报错，
 * 而不是靠 Bean 顺序偶然选中一个。
 */
@AutoConfiguration
@ConditionalOnClass(name = "org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory")
@ConditionalOnProperty(prefix = "resilio.spring.circuitbreaker", name = "enabled", havingValue = "true")
public class ResilioCircuitBreakerAutoConfiguration {

    @Bean
    public ResilioCircuitBreakerFactory resilioCircuitBreakerFactory() {
        return new ResilioCircuitBreakerFactory();
    }

    @Bean
    public ResilioReactiveCircuitBreakerFactory resilioReactiveCircuitBreakerFactory() {
        return new ResilioReactiveCircuitBreakerFactory();
    }

    @Bean
    public CircuitBreakerProviderGuard resilioCircuitBreakerProviderGuard(ListableBeanFactory beans) {
        return new CircuitBreakerProviderGuard(beans);
    }
}
