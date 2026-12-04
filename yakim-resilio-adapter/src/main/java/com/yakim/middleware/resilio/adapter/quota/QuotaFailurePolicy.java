package com.yakim.middleware.resilio.adapter.quota;

/**
 * Redis 不可用、结果未知或配置不合法时的处理方式。
 * 每条共享规则必须显式选择，不存在默认值：普通业务与登录防刷的要求相反。
 */
public enum QuotaFailurePolicy {
    /** 不可用即拒绝。用于登录防刷、额度优先的敏感资源。 */
    FAIL_CLOSED,
    /** 使用独立的每实例保底额度。普通业务默认建议。 */
    LOCAL_FALLBACK,
    /** 放行并明确标记未受共享配额保护。只能用于经审批的资源。 */
    FAIL_OPEN
}
