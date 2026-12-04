package com.yakim.middleware.resilio.spring;

import com.yakim.middleware.resilio.adapter.RejectionCode;
import com.yakim.middleware.resilio.core.Admission;

/**
 * 适配层拒绝信号。内核不构造异常，只有 HTTP 适配需要跳出调用栈时使用；
 * 异常只携带稳定原因码与重试建议，不含规则正文、资源键或内部标识，避免随响应泄露。
 */
public final class GovernedRejectionException extends RuntimeException {
    private final RejectionCode code;
    private final long retryAfterNanos;

    public GovernedRejectionException(RejectionCode code, long retryAfterNanos) {
        super(code.name());
        this.code = code;
        this.retryAfterNanos = Math.max(0, retryAfterNanos);
    }

    public static GovernedRejectionException of(Admission.Rejected rejected) {
        return new GovernedRejectionException(RejectionCode.of(rejected.reason()), rejected.retryAfterNanos());
    }

    public RejectionCode code() { return code; }
    public long retryAfterNanos() { return retryAfterNanos; }

    /** 向上取整秒；0 表示不给出重试建议。 */
    public long retryAfterSeconds() {
        return retryAfterNanos <= 0 ? 0 : (retryAfterNanos + 999_999_999L) / 1_000_000_000L;
    }

    /** 该异常不携带堆栈，拒绝是预期路径而非故障。 */
    @Override public synchronized Throwable fillInStackTrace() { return this; }
}
