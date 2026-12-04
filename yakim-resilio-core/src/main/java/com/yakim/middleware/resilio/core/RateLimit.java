package com.yakim.middleware.resilio.core;

import java.time.Duration;
import java.util.Objects;

/**
 * 每 period 的 permits 次平均速率；burst 包含当前请求，不表示额外突发。
 */
public record RateLimit(long permits, Duration period, int burst) {
    public RateLimit {
        Objects.requireNonNull(period, "period");
        if (permits <= 0 || period.isNegative() || period.isZero() || burst <= 0) {
            throw new IllegalArgumentException("速率、周期及 burst 必须为正值");
        }
        try {
            long nanos = period.toNanos();
            long interval = nanos / permits + (nanos % permits == 0 ? 0 : 1);
            long debt = Math.multiplyExact(interval, burst);
            if (debt > Long.MAX_VALUE / 4) {
                throw new IllegalArgumentException("令牌债务超出安全计时范围");
            }
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("速率参数溢出", ex);
        }
    }

    public long intervalNanos() {
        long nanos = period.toNanos();
        return nanos / permits + (nanos % permits == 0 ? 0 : 1);
    }
}
