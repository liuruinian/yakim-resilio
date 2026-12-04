package com.yakim.middleware.resilio.adapter.quota;

import java.util.Locale;

/**
 * 共享配额的稳定身份：环境、配额域与 quotaId。
 * 刻意不包含 release revision、Pod 或服务版本，否则每个版本会分裂出新桶，总量不再受控。
 */
public record SharedQuotaRef(String environment, String domain, String quotaId) {
    public SharedQuotaRef {
        validate("environment", environment);
        validate("domain", domain);
        validate("quotaId", quotaId);
    }

    private static void validate(String field, String value) {
        if (value == null || value.isBlank() || value.length() > 64) {
            throw new IllegalArgumentException(field + " 必须非空且不超过 64 字符");
        }
        if (!value.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException(field + " 只允许 A-Za-z0-9 . _ -");
        }
    }

    /** 无歧义编码，避免用分隔符简单拼接后产生碰撞。键派生需要跨包使用。 */
    public String canonical() {
        return environment.length() + ":" + environment + "|" + domain.length() + ":" + domain
                + "|" + quotaId.length() + ":" + quotaId;
    }

    /** 用于日志与诊断；不包含 subject。 */
    public String displayName() {
        return environment + "/" + domain + "/" + quotaId;
    }

    public String normalizedEnvironment() {
        return environment.toLowerCase(Locale.ROOT);
    }

    @Override
    public String toString() {
        return displayName();
    }
}
