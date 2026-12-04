package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

import com.yakim.middleware.resilio.core.LocalCircuitBreaker;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.Outcome;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreaker;
import org.springframework.cloud.client.circuitbreaker.ReactiveCircuitBreakerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 响应式 Spring Cloud CircuitBreaker 工厂。
 * <p>
 * {@code Mono.defer}/{@code Flux.defer} 保证每订阅独立取额；完成、错误、取消各结算一次，
 * 取消只记 CANCELLED 不记失败（与 webflux 适配保持一致）。fallback 仍在记账之后调用。
 */
public final class ResilioReactiveCircuitBreakerFactory
        extends ReactiveCircuitBreakerFactory<ResilioCircuitConfig, ResilioCircuitConfig.Builder> {
    private final Map<String, LocalCircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final NanoClock clock;
    private volatile Function<String, ResilioCircuitConfig> defaults = id -> ResilioCircuitConfig.builder().build();

    public ResilioReactiveCircuitBreakerFactory() { this(NanoClock.system()); }

    public ResilioReactiveCircuitBreakerFactory(NanoClock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    protected ResilioCircuitConfig.Builder configBuilder(String id) {
        return ResilioCircuitConfig.builder(configFor(id));
    }

    @Override
    public void configureDefault(Function<String, ResilioCircuitConfig> defaultConfiguration) {
        this.defaults = Objects.requireNonNull(defaultConfiguration, "defaultConfiguration");
    }

    @Override
    public ReactiveCircuitBreaker create(String id) {
        Objects.requireNonNull(id, "id");
        LocalCircuitBreaker breaker = breakers.computeIfAbsent(id,
                key -> new LocalCircuitBreaker(configFor(key).toPolicy(key), clock));
        return new ReactiveBreaker(id, breaker);
    }

    public int size() { return breakers.size(); }

    private ResilioCircuitConfig configFor(String id) {
        ResilioCircuitConfig configured = getConfigurations().get(id);
        return configured != null ? configured : defaults.apply(id);
    }

    private static final class ReactiveBreaker implements ReactiveCircuitBreaker {
        private final String id;
        private final LocalCircuitBreaker breaker;

        private ReactiveBreaker(String id, LocalCircuitBreaker breaker) {
            this.id = id;
            this.breaker = breaker;
        }

        @Override
        public <T> Mono<T> run(Mono<T> toRun, Function<Throwable, Mono<T>> fallback) {
            Objects.requireNonNull(toRun, "toRun");
            return Mono.defer(() -> {
                var check = breaker.tryAcquire();
                if (check instanceof LocalCircuitBreaker.Check.Rejected rejected) {
                    var open = new CircuitOpenException(id, rejected.retryAfterNanos());
                    return fallback != null ? fallback.apply(open) : Mono.error(open);
                }
                var permit = ((LocalCircuitBreaker.Check.Allowed) check).permit();
                long startedAt = breaker.nanoTime();
                return toRun
                        .doOnSuccess(value -> breaker.complete(permit, Outcome.SUCCESS, startedAt))
                        .doOnError(failure -> breaker.complete(permit, Outcome.FAILURE, startedAt))
                        .doOnCancel(() -> breaker.complete(permit, Outcome.CANCELLED, startedAt))
                        .onErrorResume(failure -> fallback != null ? fallback.apply(failure) : Mono.error(failure));
            });
        }

        @Override
        public <T> Flux<T> run(Flux<T> toRun, Function<Throwable, Flux<T>> fallback) {
            Objects.requireNonNull(toRun, "toRun");
            return Flux.defer(() -> {
                var check = breaker.tryAcquire();
                if (check instanceof LocalCircuitBreaker.Check.Rejected rejected) {
                    var open = new CircuitOpenException(id, rejected.retryAfterNanos());
                    return fallback != null ? fallback.apply(open) : Flux.error(open);
                }
                var permit = ((LocalCircuitBreaker.Check.Allowed) check).permit();
                long startedAt = breaker.nanoTime();
                return toRun
                        .doOnComplete(() -> breaker.complete(permit, Outcome.SUCCESS, startedAt))
                        .doOnError(failure -> breaker.complete(permit, Outcome.FAILURE, startedAt))
                        .doOnCancel(() -> breaker.complete(permit, Outcome.CANCELLED, startedAt))
                        .onErrorResume(failure -> fallback != null ? fallback.apply(failure) : Flux.error(failure));
            });
        }
    }
}
