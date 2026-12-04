package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory;

class CircuitBreakerProviderGuardTest {

    @Test
    void singleProviderPasses() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("resilioCircuitBreakerFactory", new ResilioCircuitBreakerFactory());
        assertDoesNotThrow(() -> new CircuitBreakerProviderGuard(beans).afterSingletonsInstantiated());
    }

    @Test
    void noProviderAlsoPasses() {
        assertDoesNotThrow(() -> new CircuitBreakerProviderGuard(new StaticListableBeanFactory())
                .afterSingletonsInstantiated());
    }

    @Test
    void twoBlockingProvidersFailFast() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("resilioCircuitBreakerFactory", new ResilioCircuitBreakerFactory());
        beans.addBean("resilience4jCircuitBreakerFactory", new ResilioCircuitBreakerFactory());
        var failure = assertThrows(IllegalStateException.class,
                () -> new CircuitBreakerProviderGuard(beans).afterSingletonsInstantiated());
        assertTrue(failure.getMessage().contains("resilience4jCircuitBreakerFactory"));
        assertTrue(failure.getMessage().contains("只允许一个 provider"));
    }

    @Test
    void twoReactiveProvidersFailFast() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("resilioReactiveCircuitBreakerFactory", new ResilioReactiveCircuitBreakerFactory());
        beans.addBean("resilience4jReactiveCircuitBreakerFactory", new ResilioReactiveCircuitBreakerFactory());
        assertThrows(IllegalStateException.class,
                () -> new CircuitBreakerProviderGuard(beans).afterSingletonsInstantiated());
    }

    @Test
    void blockingAndReactiveTogetherAreAllowed() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("resilioCircuitBreakerFactory", new ResilioCircuitBreakerFactory());
        beans.addBean("resilioReactiveCircuitBreakerFactory", new ResilioReactiveCircuitBreakerFactory());
        assertDoesNotThrow(() -> new CircuitBreakerProviderGuard(beans).afterSingletonsInstantiated());
        // 两个类型各只有一个实现，符合“同一服务只启用一个 provider”的语义。
        assertTrue(beans.getBeanNamesForType(CircuitBreakerFactory.class).length == 1);
    }
}
