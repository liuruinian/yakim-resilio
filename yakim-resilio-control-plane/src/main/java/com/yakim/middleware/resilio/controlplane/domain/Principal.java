package com.yakim.middleware.resilio.controlplane.domain;

import java.util.Set;

/**
 * 已认证主体。只携带「谁」和「能做什么」，不携带令牌原文或任何密钥材料，
 * 因此可以安全地写进审计与响应体。
 */
public record Principal(String subject, Set<String> roles, String issuer, boolean development) {
    public Principal {
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("subject 不能为空");
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        issuer = issuer == null ? "" : issuer;
    }

    public static Principal development(String subject) {
        return new Principal(subject, Set.of("development-admin"), "local-development", true);
    }
}
