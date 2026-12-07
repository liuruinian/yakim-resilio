package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.security.RbacPolicy;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 角色 → 操作的反查。
 * <p>
 * 管理台按钮显隐与后端 {@code @SaCheckPermission} 都依赖它，所以它错了是**双向错**：
 * 要么页面点了就 403，要么页面看不到却能直接调接口成功（后者更危险）。
 */
class RbacPolicyActionsForTest {
    private final RbacPolicy policy = RbacPolicy.of(Map.of(
            "release:write", Set.of("resilio-admin"),
            "release:read", Set.of("resilio-admin", "resilio-reader"),
            "quota:write", Set.of("resilio-admin"),
            "approval:decide", Set.of("resilio-approver")));

    @Test
    void adminSeesWriteAndReadButNotApproval() {
        // 审批是独立角色：管理员不等于审批人，这是四眼原则的一部分。
        assertEquals(Set.of("release:write", "release:read", "quota:write"),
                policy.actionsFor(Set.of("resilio-admin")));
    }

    @Test
    void readerOnlyGetsRead() {
        assertEquals(Set.of("release:read"), policy.actionsFor(Set.of("resilio-reader")));
    }

    @Test
    void multipleRolesUnion() {
        assertEquals(Set.of("release:read", "approval:decide"),
                policy.actionsFor(Set.of("resilio-reader", "resilio-approver")));
    }

    @Test
    void unknownOrEmptyRolesGetNothing() {
        // 未声明的角色必须拿到空集（默认拒绝），而不是全量。
        assertTrue(policy.actionsFor(Set.of("unknown-role")).isEmpty());
        assertTrue(policy.actionsFor(Set.of()).isEmpty());
        assertTrue(policy.actionsFor(null).isEmpty());
    }

    @Test
    void resultIsImmutableSoCallersCannotWidenTheirOwnPermissions() {
        Set<String> actions = policy.actionsFor(Set.of("resilio-reader"));
        assertThrows(UnsupportedOperationException.class, () -> actions.add("release:write"));
    }
}
