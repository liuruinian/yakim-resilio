package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.stp.SaTokenInfo;
import cn.dev33.satoken.stp.StpUtil;
import com.yakim.middleware.resilio.controlplane.app.ConsoleUserService;
import com.yakim.middleware.resilio.controlplane.app.MachineService;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import com.yakim.middleware.resilio.controlplane.security.RbacPolicy;
import jakarta.servlet.http.HttpServletRequest;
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
    private final ConsoleUserService users;
    private final RbacPolicy policy;
    
    public ConsoleSessionController(MachineService machines, ConsoleUserService users, RbacPolicy policy) {
        this.machines = machines;
        this.users = users;
        this.policy = policy;
    }
    
    /**
     * 两种登录方式：
     * <ul>
     *   <li>用户名 + 密码（页面默认，密码走 PBKDF2 校验）</li>
     *   <li>{@code authorization} 完整头值（保留给自动化：与 /api/v1 完全一致）</li>
     * </ul>
     * 同时传时以用户名为准——运维不应该在页面里粘贴机器凭据。
     */
    public record Login(String username, String password, String authorization) { }
    
    @PostMapping("/login")
    public Object login(@RequestBody Login body, HttpServletRequest request) {
        String subject;
        Set<String> roles;
        if (body.username() != null && !body.username().isBlank()) {
            ConsoleUserService.Authenticated authenticated = users
                    .authenticate(body.username(), body.password(), clientIp(request))
                    .orElseThrow(() -> new CommandRejected(
                            CommandRejected.Kind.UNAUTHORIZED, "INVALID_CREDENTIAL"));
            subject = authenticated.subject();
            roles = authenticated.roles();
        } else {
            Principal principal = machines.admin(body.authorization(), SESSION_LOGIN);
            subject = principal.subject();
            roles = principal.roles();
        }
        StpUtil.login(subject);
        // 角色写进会话：RbacStpInterface 之后按 loginId 反查权限，不再信任前端传来的角色。
        StpUtil.getSession().set(ROLES_KEY, roles);
        SaTokenInfo info = StpUtil.getTokenInfo();
    
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("tokenName", info.getTokenName());
        response.put("tokenValue", info.getTokenValue());
        response.put("subject", subject);
        response.put("roles", roles);
        // 页面用它隐藏按钮；后端每个端点仍会再校验一次。
        response.put("actions", policy.actionsFor(roles));
        return response;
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

    public record ChangePassword(String oldPassword, String newPassword) { }

    /**
     * 自助改密。要求登录态（拦截器已保证），且必须验旧密码；
     * 改完不强制重新登录——当前会话是本人，踢下去只会增加无效操作。
     */
    @PostMapping("/password")
    public Object changePassword(@RequestBody ChangePassword body) {
        users.changePassword(StpUtil.getLoginIdAsString(), body.oldPassword(), body.newPassword());
        return Map.of("changed", true);
    }

    /**
     * 取来源地址用于 IP 维度限速。优先信任反向代理写入的第一段 X-Forwarded-For；
     * 直连时退回 remoteAddr。这里只用于计频，不作为授权依据。
     */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    @SuppressWarnings("unchecked")
    private Set<String> roles() {
        Object value = StpUtil.getSession().get(ROLES_KEY);
        return value instanceof Set<?> raw ? (Set<String>) raw : Set.of();
    }
}
