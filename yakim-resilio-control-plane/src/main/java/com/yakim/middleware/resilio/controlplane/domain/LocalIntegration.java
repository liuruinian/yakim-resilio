package com.yakim.middleware.resilio.controlplane.domain;

import com.yakim.middleware.resilio.rule.protocol.RuleDocument;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Map;

/**
 * 显式本地作用域和启动配置，由基础设施注入；禁止将凭据打印到日志。
 */
public record LocalIntegration(String adminToken, String appToken, String nacosServer, String nacosUsername,
                               String nacosPassword, PrivateKey privateKey, Map<String, PublicKey> trustedKeys,
                               String action) {
    public static final String APP_ID = "00000000-0000-0000-0000-000000000001";
    public static final RuleDocument.Scope SCOPE = new RuleDocument.Scope("local", "integration", "demo-local");
    public static final String DATA_ID = "resilio-demo-local-policy.json";
    public static final String KEY_ID = "local-key-1";

    public LocalIntegration {
        trustedKeys = Map.copyOf(trustedKeys);
        if (adminToken.length() < 32 || appToken.length() < 32 || adminToken.equals(appToken)) {
            throw new IllegalArgumentException("本地管理/机器凭据必须独立且足够长");
        }
    }

    @Override
    public String toString() {
        return "LocalIntegration[credentials=REDACTED]";
    }
}
