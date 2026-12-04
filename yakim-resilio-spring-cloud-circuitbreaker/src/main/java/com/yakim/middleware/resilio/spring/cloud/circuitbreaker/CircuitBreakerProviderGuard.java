package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

import java.util.Arrays;
import java.util.function.Supplier;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;

/**
 * 单一 provider 守卫：同一容器内只允许一个阻塞式与一个响应式 CircuitBreaker 工厂。
 * <p>
 * 方案要求“同一服务只启用一个 provider，拒绝两个 Factory 都注册、靠偶然 Bean 顺序工作”。
 * 这里不尝试自动择一，而是直接让启动失败，把冲突暴露在部署阶段而不是运行期流量上。
 */
public final class CircuitBreakerProviderGuard implements SmartInitializingSingleton {
    private final ListableBeanFactory beans;

    public CircuitBreakerProviderGuard(ListableBeanFactory beans) {
        this.beans = beans;
    }

    @Override
    public void afterSingletonsInstantiated() {
        requireSingle(() -> beans.getBeanNamesForType(CircuitBreakerFactory.class), "CircuitBreakerFactory");
        requireSingle(() -> beans.getBeanNamesForType(ReactiveCircuitBreakerFactory.class),
                "ReactiveCircuitBreakerFactory");
    }

    private static void requireSingle(Supplier<String[]> names, String type) {
        String[] found = names.get();
        if (found.length > 1) {
            throw new IllegalStateException("检测到多个 " + type + " provider: " + Arrays.toString(found)
                    + "。同一服务只允许一个 provider；请移除其中一个（或关闭 "
                    + "resilio.spring.circuitbreaker.enabled），不要依赖 Bean 顺序裁决。");
        }
    }
}
