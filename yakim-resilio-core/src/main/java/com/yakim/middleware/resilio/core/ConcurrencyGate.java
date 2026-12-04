package com.yakim.middleware.resilio.core;

import java.util.concurrent.atomic.AtomicInteger;

/** 无等待队列的并发令牌；释放权仅交给准入流程及 Lease。 */
final class ConcurrencyGate {
    private final int limit;
    private final AtomicInteger active = new AtomicInteger();

    ConcurrencyGate(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("并发上限必须为正值");
        }
        this.limit = limit;
    }

    boolean tryAcquire() {
        for (;;) {
            int current = active.get();
            if (current >= limit) {
                return false;
            }
            if (active.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    void release() {
        active.decrementAndGet();
    }

    int activeCalls() {
        return active.get();
    }
}
