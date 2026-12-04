package com.yakim.middleware.resilio.core;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 固定参数的本地 GCRA 原语；无调度器、网络及逐请求对象分配。
 * 参数变更协议尚未实现，禁止通过重建实例模拟热更新。
 * 模运算允许计时器跨符号边界；两次访问间隔必须小于 2^63 纳秒减最大债务。
 */
public final class GcraLimiter {
    private final NanoClock clock;
    private final long interval;
    private final long tolerance;
    private final AtomicLong theoreticalArrival;

    public GcraLimiter(RateLimit limit, NanoClock clock) {
        Objects.requireNonNull(limit, "limit");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.interval = limit.intervalNanos();
        this.tolerance = (limit.burst() - 1L) * interval;
        this.theoreticalArrival = new AtomicLong(clock.nanoTime());
    }

    /** 0 表示本次已扣额准入；正值表示拒绝及最早重试等待纳秒，不预约未来额度。 */
    public long tryAcquire() {
        for (;;) {
            long previous = theoreticalArrival.get();
            long now = clock.nanoTime();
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
}
