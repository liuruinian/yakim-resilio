package com.yakim.middleware.resilio.core;

/**
 * 单调纳秒时钟；允许负值和自然回绕，不得使用墙钟。
 */
@FunctionalInterface
public interface NanoClock {
    static NanoClock system() {
        long origin = System.nanoTime();
        return () -> System.nanoTime() - origin;
    }

    long nanoTime();
}
