package com.yakim.middleware.resilio.adapter;

import com.yakim.middleware.resilio.core.Admission;

/**
 * 适配层拒绝码：统一 Servlet、WebFlux、Gateway 的原因与 HTTP 映射，避免各适配器自行分叉。
 * 只包含稳定原因与状态码，不含规则正文、资源键或内部标识，可安全出现在响应体中。
 */
public enum RejectionCode {
    RATE_LIMITED(429),
    CONCURRENCY_LIMITED(503),
    CIRCUIT_OPEN(503),
    NO_POLICY(503),
    POLICY_MISMATCH(503),
    /** 配置了共享配额规则，但请求里没有可识别主体；不匿名回落。 */
    SUBJECT_MISSING(400),
    /** 共享配额权威不可用且规则声明为关闭。与「确知额度不足」(429) 区分开。 */
    SHARED_QUOTA_UNAVAILABLE(503);

    private final int httpStatus;

    RejectionCode(int httpStatus) { this.httpStatus = httpStatus; }

    public int httpStatus() { return httpStatus; }

    /** core 拒绝原因到协议码的映射；新增 core 原因时编译器会提示补全。 */
    public static RejectionCode of(Admission.Reason reason) {
        return switch (reason) {
            case RATE_LIMITED -> RATE_LIMITED;
            case CONCURRENCY_LIMITED -> CONCURRENCY_LIMITED;
            case CIRCUIT_OPEN -> CIRCUIT_OPEN;
        };
    }
}
