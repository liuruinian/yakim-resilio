package com.yakim.middleware.resilio.core;

import java.util.Objects;

/**
 * 准入不执行业务，正常拒绝不构造异常；协议映射由适配器负责。
 */
public sealed interface Admission {
    enum Reason {RATE_LIMITED, CONCURRENCY_LIMITED, CIRCUIT_OPEN}

    record Allowed(Lease lease) implements Admission {
        public Allowed {
            Objects.requireNonNull(lease, "lease");
        }
    }

    /**
     * 并发/熔断拒绝使用资源策略 ID；半开探针满额亦为 CIRCUIT_OPEN，等待值为 0 表示无时间建议。
     */
    record Rejected(Reason reason, String policyId, long retryAfterNanos) implements Admission {
        public Rejected {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(policyId, "policyId");
            if (policyId.isBlank() || retryAfterNanos < 0) {
                throw new IllegalArgumentException("拒绝信息不合法");
            }
        }
    }
}
