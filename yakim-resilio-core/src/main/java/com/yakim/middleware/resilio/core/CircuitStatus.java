package com.yakim.middleware.resilio.core;

/**
 * 最近一次准入/完成后的熔断观测快照；读取本身不驱动时间或状态转换。
 */
public record CircuitStatus(State state, long calls, long failures, long slowCalls,
                            int activeProbes, int successfulProbes) {
    public enum State {DISABLED, CLOSED, OPEN, HALF_OPEN}
}
