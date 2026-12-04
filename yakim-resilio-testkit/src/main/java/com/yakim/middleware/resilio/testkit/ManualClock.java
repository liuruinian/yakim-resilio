package com.yakim.middleware.resilio.testkit;

import com.yakim.middleware.resilio.core.NanoClock;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 测试专用：只允许前进，但允许有符号 long 自然回绕。
 */
public final class ManualClock implements NanoClock {
    private final AtomicLong now;

    public ManualClock(long initialNanos) {
        now = new AtomicLong(initialNanos);
    }

    @Override
    public long nanoTime() {
        return now.get();
    }

    public void advance(Duration duration) {
        if (duration.isNegative()) {
            throw new IllegalArgumentException("单调时钟不能回拨");
        }
        now.addAndGet(duration.toNanos());
    }
}
