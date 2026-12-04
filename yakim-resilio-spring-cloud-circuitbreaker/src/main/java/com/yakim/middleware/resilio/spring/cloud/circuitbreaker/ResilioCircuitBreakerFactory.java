package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

import com.yakim.middleware.resilio.core.LocalCircuitBreaker;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.Outcome;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.CircuitBreakerFactory;

/**
 * 阻塞式 Spring Cloud CircuitBreaker 工厂，底层是内核的 {@link LocalCircuitBreaker}。
 * <p>
 * 与 Resilience4j 实现的关键差异：
 * <ul>
 *   <li>先记账再走 fallback —— fallback 成功绝不掩盖原始失败（方案红线 7）。</li>
 *   <li>配置在首次使用时固化；之后的 configure 只影响尚未创建的 id，与内核“状态不随重配置重置”一致。</li>
 *   <li>不提供 CALL_NOT_PERMITTED 之外的语义推断：响应码/业务码是否计失败由调用方决定。</li>
 * </ul>
 */
public final class ResilioCircuitBreakerFactory
        extends CircuitBreakerFactory<ResilioCircuitConfig, ResilioCircuitConfig.Builder> {
    private final Map<String, LocalCircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final NanoClock clock;
    private volatile Function<String, ResilioCircuitConfig> defaults = id -> ResilioCircuitConfig.builder().build();

    public ResilioCircuitBreakerFactory() { this(NanoClock.system()); }

    public ResilioCircuitBreakerFactory(NanoClock clock) { this.clock = Objects.requireNonNull(clock, "clock"); }

    @Override
    protected ResilioCircuitConfig.Builder configBuilder(String id) {
        return ResilioCircuitConfig.builder(configFor(id));
    }

    @Override
    public void configureDefault(Function<String, ResilioCircuitConfig> defaultConfiguration) {
        this.defaults = Objects.requireNonNull(defaultConfiguration, "defaultConfiguration");
    }

    @Override
    public CircuitBreaker create(String id) {
        Objects.requireNonNull(id, "id");
        LocalCircuitBreaker breaker = breakers.computeIfAbsent(id,
                key -> new LocalCircuitBreaker(configFor(key).toPolicy(key), clock));
        return new Breaker(id, breaker);
    }

    /** 诊断用：当前已创建且未关闭的熔断器数量。 */
    public int size() { return breakers.size(); }

    private ResilioCircuitConfig configFor(String id) {
        ResilioCircuitConfig configured = getConfigurations().get(id);
        return configured != null ? configured : defaults.apply(id);
    }

    private static final class Breaker implements CircuitBreaker {
        private final String id;
        private final LocalCircuitBreaker breaker;

        private Breaker(String id, LocalCircuitBreaker breaker) {
            this.id = id;
            this.breaker = breaker;
        }

        @Override
        public <T> T run(Supplier<T> toRun, Function<Throwable, T> fallback) {
            Objects.requireNonNull(toRun, "toRun");
            var check = breaker.tryAcquire();
            if (check instanceof LocalCircuitBreaker.Check.Rejected rejected) {
                var open = new CircuitOpenException(id, rejected.retryAfterNanos());
                return fallback != null ? fallback.apply(open) : throwOpen(open);
            }
            var permit = ((LocalCircuitBreaker.Check.Allowed) check).permit();
            long startedAt = breaker.nanoTime();
            T value;
            try {
                value = toRun.get();
            } catch (RuntimeException | Error failure) {
                // 先记录失败，再交给 fallback；否则 fallback 成功会掩盖原始失败。
                breaker.complete(permit, Outcome.FAILURE, startedAt);
                if (fallback != null) return fallback.apply(failure);
                throw failure;
            }
            breaker.complete(permit, Outcome.SUCCESS, startedAt);
            return value;
        }

        private static <T> T throwOpen(CircuitOpenException open) { throw open; }
    }
}
