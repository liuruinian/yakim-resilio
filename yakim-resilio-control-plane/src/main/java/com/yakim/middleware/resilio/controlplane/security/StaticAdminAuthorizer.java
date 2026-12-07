package com.yakim.middleware.resilio.controlplane.security;

import com.yakim.middleware.resilio.controlplane.domain.AdminAuthorizer;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;

/**
 * 静态开发令牌鉴权（默认实现）。行为与改造前完全一致，仅额外产出 {@link Principal}：
 * 以前只有布尔判定，审计里只能记「有人通过了」，现在至少能记下是哪个入口。
 * <p>
 * 它**不是**生产鉴权：令牌是长期共享秘密，没有主体区分、没有角色、无法轮换。
 */
public final class StaticAdminAuthorizer implements AdminAuthorizer {
    private final String adminToken;
    private final String appToken;
    private final String reviewerToken;
    private final Function<String, Object> sessionLookup;

    public StaticAdminAuthorizer(String adminToken, String appToken, String reviewerToken,
                                 Function<String, Object> sessionLookup) {
        this.adminToken = adminToken;
        this.appToken = appToken;
        this.reviewerToken = reviewerToken;
        this.sessionLookup = sessionLookup;
    }

    @Override
    public Principal authorize(String authorization, String action) {
        // 开发模式令牌没有角色概念，action 仅用于审计，不参与判定。
        String token = AdminAuthorizer.bearerToken(authorization);
        if (equal(token, adminToken)) return Principal.development("static-admin-token");
        // 第二把钥匙：主体名不同，才能让「四眼原则」在本地也走得通正向路径。
        // 注意：它仍然只是另一个长期共享秘密，不是生产级身份，不能代替 OIDC。
        if (equal(token, reviewerToken)) return Principal.development("static-reviewer-token");
        // 应用令牌与 SDK 会话都不是管理员：明确区分 403 与 401，避免客户端反复重试。
        if (equal(token, appToken) || sessionLookup.apply(RuleCodec.sha256(token)) != null) {
            throw new CommandRejected(CommandRejected.Kind.FORBIDDEN, "ADMIN_REQUIRED");
        }
        throw new CommandRejected(CommandRejected.Kind.UNAUTHORIZED, "INVALID_CREDENTIAL");
    }

    private static boolean equal(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(RuleCodec.sha256(a).getBytes(StandardCharsets.US_ASCII),
                RuleCodec.sha256(b).getBytes(StandardCharsets.US_ASCII));
    }
}
