package com.yakim.middleware.resilio.controlplane.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.yakim.middleware.resilio.controlplane.domain.AdminAuthorizer;
import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 审计装饰器：通过与被拒都要留痕，且审计失败不得改变鉴权结果。 */
class AuditingAdminAuthorizerTest {
    private static final Principal ADMIN = new Principal("user-42", java.util.Set.of("resilio-admin"), "idp", false);

    @Test
    void grantedAttemptIsRecordedWithTheActor() {
        List<String> rows = new ArrayList<>();
        AdminAuthorizer authorizer = new AuditingAdminAuthorizer(
                (authorization, action) -> ADMIN, recorder(rows));

        assertSame(ADMIN, authorizer.authorize("Bearer good", "quota:write"));
        assertEquals(List.of("user-42|quota:write|GRANTED|"), rows);
    }

    @Test
    void deniedAttemptIsRecordedWithTheReasonAndRethrown() {
        List<String> rows = new ArrayList<>();
        AdminAuthorizer authorizer = new AuditingAdminAuthorizer((authorization, action) -> {
            throw new CommandRejected(CommandRejected.Kind.FORBIDDEN, "ROLE_REQUIRED");
        }, recorder(rows));

        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> authorizer.authorize("Bearer good", "quota:write"));
        // 未认证时没有可信主体，只能记 anonymous；原因码必须留下，便于排查暴力尝试。
        assertEquals(List.of("anonymous|quota:write|DENIED|ROLE_REQUIRED"), rows);
        assertEquals(CommandRejected.Kind.FORBIDDEN, rejected.kind());
    }

    @Test
    void auditFailureDoesNotChangeTheAuthorizationOutcome() {
        AuditStore exploding = (actor, action, result, reason) -> {
            throw new IllegalStateException("audit table unavailable");
        };
        AdminAuthorizer granted = new AuditingAdminAuthorizer((authorization, action) -> ADMIN, exploding);
        assertSame(ADMIN, granted.authorize("Bearer good", "release:write"),
                "审计写不进去不能让管理面整体不可用");

        AdminAuthorizer denied = new AuditingAdminAuthorizer((authorization, action) -> {
            throw new CommandRejected(CommandRejected.Kind.UNAUTHORIZED, "TOKEN_EXPIRED");
        }, exploding);
        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> denied.authorize("Bearer good", "release:write"));
        assertEquals("TOKEN_EXPIRED", rejected.getMessage(), "审计失败不能把 401 变成 500");
    }

    @Test
    void nullStoreDegradesToNoopInsteadOfFailingEveryRequest() {
        AdminAuthorizer authorizer = new AuditingAdminAuthorizer((authorization, action) -> ADMIN, null);
        assertSame(ADMIN, authorizer.authorize("Bearer good", "release:write"));
    }

    private static AuditStore recorder(List<String> rows) {
        return (actor, action, result, reason) -> rows.add(actor + "|" + action + "|" + result + "|" + reason);
    }
}
