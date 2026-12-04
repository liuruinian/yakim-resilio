package com.yakim.middleware.resilio.core;

import java.time.Duration;
import java.util.Objects;

/**
 * 熔断固定参数；比例采用基点（1～10000），TIME 窗口以有限个时间桶统计完成结果。
 */
public record CircuitPolicy(WindowType windowType, int windowSize, Duration bucketDuration,
                            int minCalls, int failureRateBps, int slowCallRateBps,
                            Duration slowCallDuration, Duration openDuration, Duration openJitter,
                            int halfOpenMaxCalls, Duration halfOpenMaxDuration) {
    static final long MAX_NANOS = Long.MAX_VALUE / 4;

    public CircuitPolicy {
        Objects.requireNonNull(windowType, "windowType");
        Objects.requireNonNull(bucketDuration, "bucketDuration");
        int maxSize = windowType == WindowType.COUNT ? 65_536 : 1_024;
        if (windowSize <= 0 || windowSize > maxSize || minCalls <= 0
                || (windowType == WindowType.COUNT && minCalls > windowSize)) {
            throw new IllegalArgumentException("窗口大小或最小样本数不合法");
        }
        if (windowType == WindowType.COUNT) {
            if (!bucketDuration.isZero()) throw new IllegalArgumentException("COUNT 不使用时间桶");
        } else {
            long width = nanos(bucketDuration, false);
            if (width > MAX_NANOS / windowSize) throw new IllegalArgumentException("时间窗口跨度过大");
        }
        if (failureRateBps <= 0 || failureRateBps > 10_000 || slowCallRateBps <= 0 || slowCallRateBps > 10_000) {
            throw new IllegalArgumentException("熔断比例必须在 1～10000 基点之间");
        }
        nanos(slowCallDuration, false);
        long open = nanos(openDuration, false);
        long jitter = nanos(openJitter, true);
        if (open > MAX_NANOS - jitter) throw new IllegalArgumentException("OPEN 等待与 jitter 之和过大");
        nanos(halfOpenMaxDuration, false);
        if (halfOpenMaxCalls <= 0 || halfOpenMaxCalls > 65_536) {
            throw new IllegalArgumentException("半开探针数必须在 1～65536 之间");
        }
    }

    static long nanos(Duration value, boolean allowZero) {
        Objects.requireNonNull(value, "duration");
        try {
            long result = value.toNanos();
            if (result < 0 || (!allowZero && result == 0) || result > MAX_NANOS) {
                throw new IllegalArgumentException("时长超出安全计时范围");
            }
            return result;
        } catch (ArithmeticException ex) {
            throw new IllegalArgumentException("时长溢出", ex);
        }
    }

    public enum WindowType {COUNT, TIME}
}
