package com.yakim.middleware.resilio.controlplane.security;

import com.yakim.middleware.resilio.controlplane.domain.AdminAuthorizer;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * OIDC 令牌 + RBAC 鉴权。
 * <p>
 * 验签失败与权限不足刻意分开：前者是 {@code UNAUTHORIZED}（令牌不可信，客户端应重新取令牌），
 * 后者是 {@code FORBIDDEN}（令牌可信但无权做这件事，重试无用）。混成一个码会让客户端
 * 在无权限时反复刷新令牌，把 IdP 打满。
 */
public final class OidcAuthorizer implements AdminAuthorizer {
    private final JwtVerifier verifier;
    private final RbacPolicy policy;
    private final String requiredAction;
    private final Supplier<Instant> clock;

    public OidcAuthorizer(JwtVerifier verifier, RbacPolicy policy, String requiredAction) {
        this(verifier, policy, requiredAction, Instant::now);
    }

    public OidcAuthorizer(JwtVerifier verifier, RbacPolicy policy, String requiredAction,
                          Supplier<Instant> clock) {
        if (requiredAction == null || requiredAction.isBlank()) {
            throw new IllegalArgumentException("必须声明该端点需要的操作权限");
        }
        this.verifier = verifier;
        this.policy = policy;
        this.requiredAction = requiredAction;
        this.clock = clock;
    }

    @Override
    public Principal authorize(String authorization) {
        String token = AdminAuthorizer.bearerToken(authorization);
        Principal principal;
        try {
            principal = verifier.verify(token, clock.get());
        } catch (JwtVerifier.JwtRejected rejected) {
            // 只回稳定原因码，不回令牌内容或公钥信息。
            throw new CommandRejected(CommandRejected.Kind.UNAUTHORIZED, rejected.reason());
        }
        if (!policy.permits(principal, requiredAction)) {
            throw new CommandRejected(CommandRejected.Kind.FORBIDDEN, "ROLE_REQUIRED");
        }
        return principal;
    }
}
