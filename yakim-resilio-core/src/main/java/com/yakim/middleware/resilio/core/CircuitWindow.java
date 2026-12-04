package com.yakim.middleware.resilio.core;

import java.util.Arrays;

/**
 * 仅在所属资源屏障内访问；COUNT 精确淘汰，TIME 整桶淘汰（边缘误差小于桶宽）。
 */
final class CircuitWindow {
    private static final long MAX_SAMPLES = Long.MAX_VALUE / 10_000;
    private final byte[] outcomes;
    private final long[][] buckets;
    private final int size;
    private final long width;
    private int cursor;
    private boolean initialized;
    private long bucketStart;
    private long calls;
    private long failures;
    private long slowCalls;

    CircuitWindow(CircuitPolicy policy) {
        size = policy.windowSize();
        width = policy.bucketDuration().toNanos();
        outcomes = policy.windowType() == CircuitPolicy.WindowType.COUNT ? new byte[size] : null;
        buckets = outcomes == null ? new long[3][size] : null;
    }

    void advance(long now) {
        if (buckets == null) return;
        if (!initialized) {
            initialized = true;
            bucketStart = now;
            return;
        }
        long elapsed = now - bucketStart;
        if (elapsed < width) return;
        long steps = elapsed / width;
        if (steps >= size) {
            clear();
            initialized = true;
            bucketStart = now - elapsed % width;
            return;
        }
        for (int i = 0; i < steps; i++) {
            cursor = (cursor + 1) % size;
            calls -= buckets[0][cursor];
            failures -= buckets[1][cursor];
            slowCalls -= buckets[2][cursor];
            buckets[0][cursor] = buckets[1][cursor] = buckets[2][cursor] = 0;
        }
        bucketStart += steps * width;
    }

    boolean record(long now, boolean failure, boolean slow) {
        advance(now);
        if (outcomes != null) {
            int old = outcomes[cursor];
            if (old != 0) calls--;
            if ((old & 2) != 0) failures--;
            if ((old & 4) != 0) slowCalls--;
            outcomes[cursor] = (byte) (1 | (failure ? 2 : 0) | (slow ? 4 : 0));
            cursor = (cursor + 1) % size;
        } else {
            // 超出可精确比较范围时保守熔断，不能回绕计数后放行。
            if (calls >= MAX_SAMPLES) return false;
            buckets[0][cursor]++;
            if (failure) buckets[1][cursor]++;
            if (slow) buckets[2][cursor]++;
        }
        calls++;
        if (failure) failures++;
        if (slow) slowCalls++;
        return true;
    }

    boolean shouldOpen(CircuitPolicy policy) {
        return calls >= policy.minCalls()
                && (failures * 10_000 >= calls * policy.failureRateBps()
                || slowCalls * 10_000 >= calls * policy.slowCallRateBps());
    }

    void clear() {
        if (outcomes != null) Arrays.fill(outcomes, (byte) 0);
        if (buckets != null) for (long[] bucket : buckets) Arrays.fill(bucket, 0);
        cursor = 0;
        initialized = false;
        calls = failures = slowCalls = 0;
    }

    long calls() {
        return calls;
    }

    long failures() {
        return failures;
    }

    long slowCalls() {
        return slowCalls;
    }
}
