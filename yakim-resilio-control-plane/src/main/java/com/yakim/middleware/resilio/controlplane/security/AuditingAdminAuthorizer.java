package com.yakim.middleware.resilio.controlplane.security;

import com.yakim.middleware.resilio.controlplane.domain.AdminAuthorizer;
import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/**
 * 鉴权审计装饰器：通过与被拒都记。
 * <p>
 * 关键取舍：**审计写入失败不能改变鉴权结果**。审计是观测手段，不是准入条件；
 * 让「审计表写不进去」变成「管理面全部不可用」就是把观测缺陷放大成可用性故障。
 * 代价是极端情况下可能丢审计条目，因此这里必须留下显式告警。
 */
public final class AuditingAdminAuthorizer implements AdminAuthorizer {
    private static final Log LOG = LogFactory.getLog(AuditingAdminAuthorizer.class);
    private static final String ANONYMOUS = "anonymous";

    private final AdminAuthorizer delegate;
    private final AuditStore audit;

    public AuditingAdminAuthorizer(AdminAuthorizer delegate, AuditStore audit) {
        this.delegate = delegate;
        this.audit = audit == null ? AuditStore.NOOP : audit;
    }

    @Override
    public Principal authorize(String authorization, String action) {
        try {
            Principal principal = delegate.authorize(authorization, action);
            record(principal.subject(), action, "GRANTED", "");
            return principal;
        } catch (CommandRejected rejected) {
            // 未认证时没有可信主体，只能记 anonymous；原因码仍然保留，便于排查暴力尝试。
            record(ANONYMOUS, action, "DENIED", rejected.getMessage());
            throw rejected;
        }
    }

    private void record(String actor, String action, String result, String reason) {
        try {
            audit.record(actor, action, result, reason);
        } catch (RuntimeException failure) {
            LOG.warn("鉴权审计写入失败（不影响本次鉴权结果）: action=" + action + ", result=" + result,
                    failure);
        }
    }
}
