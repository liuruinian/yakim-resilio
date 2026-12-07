package com.yakim.middleware.resilio.controlplane.security;

import cn.dev33.satoken.stp.StpInterface;
import cn.dev33.satoken.stp.StpUtil;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 把 Sa-Token 的权限查询接到同一份 {@link RbacPolicy} 上。
 * <p>
 * 角色在登录时写进 Sa-Token 会话，这里只做反查：`@SaCheckPermission("quota:write")`
 * 与页面按钮显隐因此用同一个授权表，不会出现「页面能点、后端拒绝」或反过来的偏差。
 * 未声明的操作由 {@link RbacPolicy#actionsFor} 返回为空，即默认拒绝。
 */
@Component
public class RbacStpInterface implements StpInterface {
    private static final String ROLES_KEY = "roles";

    private final RbacPolicy policy;

    public RbacStpInterface(RbacPolicy policy) {
        this.policy = policy;
    }

    @Override
    public List<String> getPermissionList(Object loginId, String loginType) {
        return List.copyOf(policy.actionsFor(roles(loginId)));
    }

    @Override
    public List<String> getRoleList(Object loginId, String loginType) {
        return List.copyOf(roles(loginId));
    }

    private Set<String> roles(Object loginId) {
        var session = StpUtil.getSessionByLoginId(loginId, false);
        if (session == null) return Set.of();
        Object value = session.get(ROLES_KEY);
        if (!(value instanceof Set<?> raw)) return Set.of();
        return raw.stream().filter(String.class::isInstance).map(String.class::cast)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }
}
