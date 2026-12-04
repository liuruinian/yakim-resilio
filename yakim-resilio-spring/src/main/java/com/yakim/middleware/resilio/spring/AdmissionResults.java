package com.yakim.middleware.resilio.spring;

import com.yakim.middleware.resilio.core.Outcome;

/**
 * 入站结果分类：4xx 属客户端/业务拒绝，不记为依赖失败；5xx 与异常计失败。
 */
public final class AdmissionResults {
    private AdmissionResults() {
    }

    public static Outcome classify(int httpStatus, Throwable failure) {
        if (failure != null) return Outcome.FAILURE;
        if (httpStatus >= 500) return Outcome.FAILURE;
        if (httpStatus >= 400) return Outcome.CANCELLED;
        return Outcome.SUCCESS;
    }
}
