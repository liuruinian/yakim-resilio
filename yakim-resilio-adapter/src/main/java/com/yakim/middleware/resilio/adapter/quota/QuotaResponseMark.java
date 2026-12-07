package com.yakim.middleware.resilio.adapter.quota;

/**
 * 降级放行的响应标记。与 Web 框架无关：只产出「头名」和「头值」，
 * Servlet / WebFlux / Gateway 各自把它写进自己的响应对象。
 * <p>
 * 没有它，降级响应与正常放行完全同构，调用方无法区分「已受保护」和「只是在放行」；
 * 方案明确把「降级不可观测」列为接入指标前不得当成已受保护的理由。
 */
public final class QuotaResponseMark {

    /** 降级标记头：值是稳定的故障策略名（FAIL_OPEN / LOCAL_FALLBACK），不含内部细节。 */
    public static final String HEADER = "X-Resilio-Quota-Degraded";

    private QuotaResponseMark() {
    }

    /**
     * 从 Degraded.reason（形如 {@code FAIL_OPEN:connection refused}）提取策略名。
     * 提取不出时回退为通用标记，保证「降级一定可见」这条不变量不丢。
     */
    public static String policyOf(String reason) {
        int colon = reason == null ? -1 : reason.indexOf(':');
        return colon > 0 ? reason.substring(0, colon) : "DEGRADED";
    }
}
