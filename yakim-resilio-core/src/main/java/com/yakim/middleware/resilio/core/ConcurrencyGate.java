package com.yakim.middleware.resilio.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 无等待队列的并发令牌；释放权仅交给准入流程及 Lease。
 */
final class ConcurrencyGate {
    private final AtomicInteger active = new AtomicInteger();
    private int limit;

    ConcurrencyGate(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("并发上限必须为正值");
        }
        this.limit = limit;
    }

    boolean tryAcquire() {
        for (; ; ) {
            int current = active.get();
            if (current >= limit) {
                return false;
            }
            if (active.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /**
     * 由资源屏障串行调用；降低上限不得撤销真实在途占用。
     */
    void reconfigure(int nextLimit) {
        limit = nextLimit;
    }

    void release() {
        active.decrementAndGet();
    }

    int activeCalls() {
        return active.get();
    }
}
