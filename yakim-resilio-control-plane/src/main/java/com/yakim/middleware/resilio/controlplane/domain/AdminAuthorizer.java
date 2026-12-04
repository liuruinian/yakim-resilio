package com.yakim.middleware.resilio.controlplane.domain;

/**
 * 管理面鉴权端口。两种实现：静态开发令牌（默认，行为与既有验收完全一致）与
 * OIDC 令牌验签 + RBAC（显式开启）。放在领域层是为了让应用层不感知 Spring Security 或 JWT 库。
 */
public interface AdminAuthorizer {
    /**
     * @return 通过鉴权的主体
     * @throws CommandRejected 未通过（保持既有错误码语义，便于既有客户端行为不变）
     */
    Principal authorize(String authorization);

    /**
     * 解析 Bearer 头。两种实现共用同一份解析，避免一个实现的宽松长尾变成绕过入口。
     * <p>
     * 刻意不限制令牌长度：JWT 长度随声名增多而变，加长度上界会把合法令牌误判成
     * BEARER_REQUIRED，而长度对字符串比较本身没有任何安全价值。
     */
    static String bearerToken(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            throw new CommandRejected(CommandRejected.Kind.UNAUTHORIZED, "BEARER_REQUIRED");
        }
        String token = authorization.substring(7);
        if (token.isBlank()) {
            throw new CommandRejected(CommandRejected.Kind.UNAUTHORIZED, "BEARER_REQUIRED");
        }
        return token;
    }
}
