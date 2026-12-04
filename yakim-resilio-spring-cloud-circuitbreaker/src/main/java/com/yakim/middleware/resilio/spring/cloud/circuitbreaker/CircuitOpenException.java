package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

/**
 * 熔断打开时的拒绝信号，供阻塞与响应式适配共用。
 * 只携带熔断器标识与重试建议，不含上游响应或凭据；fallback 会收到这个异常。
 */
public final class CircuitOpenException extends RuntimeException {
    private final String circuitId;
    private final long retryAfterNanos;

    public CircuitOpenException(String circuitId, long retryAfterNanos) {
        super("circuit open: " + circuitId);
        this.circuitId = circuitId;
        this.retryAfterNanos = Math.max(0, retryAfterNanos);
    }

    public String circuitId() { return circuitId; }

    public long retryAfterNanos() { return retryAfterNanos; }

    public long retryAfterSeconds() {
        return retryAfterNanos <= 0 ? 0 : (retryAfterNanos + 999_999_999L) / 1_000_000_000L;
    }

    /** 熔断拒绝是预期路径，不需要堆栈。 */
    @Override public synchronized Throwable fillInStackTrace() { return this; }
}
