package com.yakim.middleware.resilio.rule.protocol;

import java.util.List;
import java.util.Objects;

/**
 * 原始 payload 使用 Base64 保留精确字节，外层 JSON 排序不影响签名。
 */
public record RuleEnvelope(int schemaVersion, RuleDocument.Scope scope, long revision,
                           List<String> minCapabilities, String keyId, String payloadBase64,
                           String checksum, String signatureBase64) {
    public RuleEnvelope {
        Objects.requireNonNull(scope);
        if (schemaVersion <= 0 || revision < 0) throw new IllegalArgumentException("版本非法");
        minCapabilities = List.copyOf(minCapabilities);
        if (minCapabilities.size() > 16 || minCapabilities.stream().distinct().count() != minCapabilities.size()) {
            throw new IllegalArgumentException("能力声明非法");
        }
        minCapabilities.forEach(RuleDocument::key);
        RuleDocument.key(keyId);
        Objects.requireNonNull(payloadBase64);
        if (checksum == null || !checksum.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("checksum 非法");
        Objects.requireNonNull(signatureBase64);
    }
}
