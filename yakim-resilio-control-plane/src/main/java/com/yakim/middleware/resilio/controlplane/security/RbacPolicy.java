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

    /**
     * 反查：给定角色能执行哪些操作。
     * 管理台下拉菜单与后端校验共用这份结果，避免「页面显示了但后端不认」。
     */
    public Set<String> actionsFor(Set<String> roles) {
        if (roles == null || roles.isEmpty()) return Set.of();
        Set<String> allowed = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, Set<String>> entry : actionRoles.entrySet()) {
            for (String role : roles) {
                if (entry.getValue().contains(role)) {
                    allowed.add(entry.getKey());
                    break;
                }
            }
        }
        return java.util.Collections.unmodifiableSet(allowed);
    }
}
