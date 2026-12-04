package com.yakim.middleware.resilio.core;

import java.math.BigInteger;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 固定参数的本地 GCRA 原语；无调度器、网络及逐请求对象分配。
 * 独立实例参数固定；LocalGuard 在资源屏障内迁移债务后原子安装新参数，不能重新发满桶。
 * 模运算允许计时器跨符号边界；两次访问间隔必须小于 2^63 纳秒减最大债务。
 */
public final class GcraLimiter {
    private final NanoClock clock;
    private final long interval;
    private final long tolerance;
    private final AtomicLong theoreticalArrival;

    public GcraLimiter(RateLimit limit, NanoClock clock) {
        this(limit, clock, Objects.requireNonNull(clock, "clock").nanoTime());
    }

    GcraLimiter(RateLimit limit, NanoClock clock, long arrival) {
        Objects.requireNonNull(limit, "limit");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.interval = limit.intervalNanos();
        this.tolerance = (limit.burst() - 1L) * interval;
        this.theoreticalArrival = new AtomicLong(arrival);
    }

    /**
     * 0 表示本次已扣额准入；正值表示拒绝及最早重试等待纳秒，不预约未来额度。
     */
    public long tryAcquire() {
        return tryAcquireAt(clock.nanoTime());
    }

    long tryAcquireAt(long now) {
        for (; ; ) {
            long previous = theoreticalArrival.get();
            long debt = previous - now;
            if (debt > tolerance) {
                return debt - tolerance;
            }
            // 这里的加法有意采用模 2^64 运算，不能改用 Math.addExact。
            long next = (debt > 0 ? previous : now) + interval;
            if (theoreticalArrival.compareAndSet(previous, next)) {
                return 0;
            }
        }
    }

    /**
     * 仅供 Guard 在屏障内预计算，不改动本实例；null 表示转换超出安全范围。
     */
    GcraLimiter reconfigured(RateLimit next, long now) {
        long debt = Math.max(0, theoreticalArrival.get() - now);
        BigInteger divisor = BigInteger.valueOf(interval);
        BigInteger converted = BigInteger.valueOf(debt).multiply(BigInteger.valueOf(next.intervalNanos()))
                .add(divisor).subtract(BigInteger.ONE).divide(divisor).max(BigInteger.valueOf(debt));
        if (converted.compareTo(BigInteger.valueOf(Long.MAX_VALUE / 4)) > 0) return null;
        return new GcraLimiter(next, clock, now + converted.longValueExact());
    }
}
