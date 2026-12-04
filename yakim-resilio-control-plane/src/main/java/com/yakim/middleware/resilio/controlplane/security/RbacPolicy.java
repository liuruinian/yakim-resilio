package com.yakim.middleware.resilio.controlplane.security;

import com.yakim.middleware.resilio.controlplane.domain.Principal;
import java.util.Map;
import java.util.Set;

/**
 * 基于角色的操作授权。
 * <p>
 * 未声明的操作一律拒绝：新增端点时如果忘了配角色，结果是 403 而不是默认放行。
 * 这是刻意的失败方向——默认放行的授权表在演进中会静默扩大攻击面。
 */
public final class RbacPolicy {
    private final Map<String, Set<String>> actionRoles;

    private RbacPolicy(Map<String, Set<String>> actionRoles) {
        this.actionRoles = Map.copyOf(actionRoles);
    }

    public static RbacPolicy of(Map<String, Set<String>> actionRoles) {
        return new RbacPolicy(actionRoles);
    }

    public boolean permits(Principal principal, String action) {
        if (principal == null || action == null) return false;
        Set<String> allowed = actionRoles.get(action);
        if (allowed == null || allowed.isEmpty()) return false;
        for (String role : principal.roles()) {
            if (allowed.contains(role)) return true;
        }
        return false;
    }

    public Set<String> actions() {
        return actionRoles.keySet();
    }
}
