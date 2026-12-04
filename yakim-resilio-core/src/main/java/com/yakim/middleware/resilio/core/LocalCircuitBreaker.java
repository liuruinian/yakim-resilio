package com.yakim.middleware.resilio.core;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 可独立使用的本地熔断器：只含熔断语义，不叠加并发或速率限制。
 * <p>
 * 供出站依赖保护复用（例如 Spring Cloud {@code CircuitBreakerFactory}），
 * 与 {@link LocalGuard} 共用同一状态机与同一套“物理探针不随代际重置”不变量。
 * <p>
 * 同一个 {@link Permit} 只会被结算一次；重复结算被忽略，不会二次扣减探针占用。
 * 注入时钟与随机源必须线程安全，采样在屏障外完成。
 */
public final class LocalCircuitBreaker {
    /** 准入结果；拒绝携带最早可重试等待，0 表示无时间建议。 */
    public sealed interface Check {
        record Allowed(Permit permit) implements Check { }
        record Rejected(long retryAfterNanos) implements Check { }
    }

    /** 不透明凭证；构造器私有，只能在对应实例上结算。 */
    public static final class Permit {
        private final LocalCircuitBreaker owner;
        private final CircuitBreaker.Permit delegate;
        private final AtomicBoolean settled = new AtomicBoolean();

        private Permit(LocalCircuitBreaker owner, CircuitBreaker.Permit delegate) {
            this.owner = owner;
            this.delegate = delegate;
        }
    }

    private final CircuitBreaker breaker;
    private final NanoClock clock;
    private final LongSupplier entropy;
    private final ReentrantLock barrier = new ReentrantLock();
    private long lastTime;

    public LocalCircuitBreaker(CircuitPolicy policy, NanoClock clock) {
        this(policy, clock, () -> ThreadLocalRandom.current().nextLong());
    }

    public LocalCircuitBreaker(CircuitPolicy policy, NanoClock clock, LongSupplier entropy) {
        Objects.requireNonNull(policy, "policy");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.entropy = Objects.requireNonNull(entropy, "entropy");
        this.breaker = new CircuitBreaker(policy);
        this.lastTime = clock.nanoTime();
    }

    public Check tryAcquire() {
        long sample = clock.nanoTime();
        long random = sampleEntropy();
        barrier.lock();
        try {
            long now = lastTime = normalized(sample);
            CircuitBreaker.Permit permit = breaker.tryAcquire(now, random);
            if (permit == null) return new Check.Rejected(breaker.retryAfter(now));
            return new Check.Allowed(new Permit(this, permit));
        } finally {
            barrier.unlock();
        }
    }

    /** 结算一次真实调用；只接受本实例签发且未结算过的凭证。 */
    public void complete(Permit permit, Outcome result, long startedAtNanos) {
        Objects.requireNonNull(permit, "permit");
        Objects.requireNonNull(result, "result");
        if (permit.owner != this) throw new IllegalArgumentException("凭证不属于当前熔断器");
        if (!permit.settled.compareAndSet(false, true)) return;
        long sample = clock.nanoTime();
        long random = sampleEntropy();
        barrier.lock();
        try {
            long now = lastTime = normalized(sample);
            breaker.complete(permit.delegate, result, Math.max(0, sample - startedAtNanos), now, random);
        } finally {
            barrier.unlock();
        }
    }

    /** 供适配层取与内部一致的时间基准，避免耗时统计混用两个时钟。 */
    public long nanoTime() {
        return clock.nanoTime();
    }

    public CircuitStatus status() {
        barrier.lock();
        try {
            return breaker.status();
        } finally {
            barrier.unlock();
        }
    }

    private long sampleEntropy() {
        return entropy.getAsLong();
    }

    private long normalized(long sample) {
        return sample - lastTime >= 0 ? sample : lastTime;
    }
}
