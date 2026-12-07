package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.yakim.middleware.resilio.controlplane.app.MachineService;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import com.yakim.middleware.resilio.controlplane.security.RbacPolicy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台会话。登录用现有机器凭据换取 Sa-Token 会话，之后页面只带 {@code satoken} 头。
 * <p>
 * 为什么不让页面直接带 bearer：令牌存在浏览器里就必然面临 XSS 取走的风险，
 * 而且无法区分「人操作」与「脚本操作」。换成短期会话后，退出登录可以立即失效。
 */
@RestController
@RequestMapping("/console/api/session")
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleSessionController {
    private static final String SESSION_LOGIN = "session:login";
    private static final String ROLES_KEY = "roles";

    private final MachineService machines;
    private final RbacPolicy policy;

    public ConsoleSessionController(MachineService machines, RbacPolicy policy) {
        this.machines = machines;
        this.policy = policy;
    }

    /** {@code authorization} 传完整头值（如 {@code Bearer xxx}），与 /api/v1 完全一致。 */
    public record Login(String authorization) { }

    @PostMapping("/login")
    public Object login(@RequestBody Login body) {
        Principal principal = machines.admin(body.authorization(), SESSION_LOGIN);
        StpUtil.login(principal.subject());
        // 角色写进会话：RbacStpInterface 之后按 loginId 反查权限，不再信任前端传来的角色。
        StpUtil.getSession().set(ROLES_KEY, principal.roles());
        SaTokenInfo info = StpUtil.getTokenInfo();

        Map<String, Object> body2 = new LinkedHashMap<>();
        body2.put("tokenName", info.getTokenName());
        body2.put("tokenValue", info.getTokenValue());
        body2.put("subject", principal.subject());
        body2.put("roles", principal.roles());
        // 页面用它隐显按钮；后端每个端点仍会再校验一次。
        body2.put("actions", policy.actionsFor(principal.roles()));
        return body2;
    }

    @GetMapping("/me")
    public Object me() {
        String subject = StpUtil.getLoginIdAsString();
        Set<String> roles = roles();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("subject", subject);
        body.put("roles", roles);
        body.put("actions", policy.actionsFor(roles));
        return body;
    }

    @PostMapping("/logout")
    public Object logout() {
        StpUtil.logout();
        return Map.of("loggedOut", true);
    }

    @SuppressWarnings("unchecked")
    private Set<String> roles() {
        Object value = StpUtil.getSession().get(ROLES_KEY);
        return value instanceof Set<?> raw ? (Set<String>) raw : Set.of();
    }
}
