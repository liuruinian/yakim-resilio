package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.stp.StpUtil;
import com.yakim.middleware.resilio.controlplane.app.ConsoleUserService;
import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.ConsoleUserStore;
import com.yakim.middleware.resilio.controlplane.security.PasswordHasher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台账号管理。
 * <p>
 * 只做「增 / 改角色启用位 / 重置密码」三件事，刻意不做删除：账号关联审计记录，
 * 删除会让历史审计失去主体；停用（enabled=false）已经能满足离职场景。
 */
@RestController
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleUserController {
    private static final String USER_READ = "user:read";
    private static final String USER_WRITE = "user:write";

    private final ConsoleUserStore users;
    private final ConsoleUserService service;
    private final AuditStore audit;

    public ConsoleUserController(ConsoleUserStore users, ConsoleUserService service, AuditStore audit) {
        this.users = users;
        this.service = service;
        this.audit = audit;
    }

    public record Create(String username, String password, String roles) { }

    public record Meta(String roles, boolean enabled) { }

    public record Reset(String password) { }

    @GetMapping("/console/api/users")
    @SaCheckPermission(USER_READ)
    public Object list() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ConsoleUserStore.ConsoleUser user : users.list()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("username", user.username());
            view.put("roles", user.roles());
            // 绝不返回 password_hash。
            view.put("enabled", user.enabled());
            items.add(view);
        }
        return Map.of("items", items);
    }

    @PostMapping("/console/api/users")
    @SaCheckPermission(USER_WRITE)
    public Object create(@RequestBody Create body) {
        String username = body.username() == null ? "" : body.username().trim();
        try {
            if (!username.matches("[A-Za-z0-9._-]{3,32}")) {
                throw new CommandRejected(CommandRejected.Kind.INVALID, "INVALID_USERNAME");
            }
            ConsoleUserService.requirePasswordPolicy(body.password());
            if (users.find(username).isPresent()) {
                throw new CommandRejected(CommandRejected.Kind.CONFLICT, "USER_EXISTS");
            }
            users.insertIfAbsent(username, PasswordHasher.hash(body.password()), normalizeRoles(body.roles()));
            // 账号变更是审计重点：成功记 GRANTED，失败也在 catch 里记 DENIED。
            audit.record(StpUtil.getLoginIdAsString(), "user:create", "GRANTED", "", username);
            return Map.of("username", username, "created", true);
        } catch (CommandRejected failure) {
            audit.record(StpUtil.getLoginIdAsString(), "user:create", "DENIED", failure.getMessage(), username);
            throw failure;
        }
    }

    @PutMapping("/console/api/users/{username}")
    @SaCheckPermission(USER_WRITE)
    public Object update(@PathVariable("username") String username, @RequestBody Meta body) {
        try {
            ConsoleUserStore.ConsoleUser existing = users.find(username)
                    .orElseThrow(() -> new CommandRejected(CommandRejected.Kind.NOT_FOUND, "USER_NOT_FOUND"));
            users.updateMeta(existing.username(), normalizeRoles(body.roles()), body.enabled());
            audit.record(StpUtil.getLoginIdAsString(), "user:update", "GRANTED",
                    body.enabled() ? "" : "DISABLED", existing.username());
            return Map.of("username", existing.username(), "enabled", body.enabled());
        } catch (CommandRejected failure) {
            audit.record(StpUtil.getLoginIdAsString(), "user:update", "DENIED", failure.getMessage(), username);
            throw failure;
        }
    }

    @PostMapping("/console/api/users/{username}/password")
    @SaCheckPermission(USER_WRITE)
    public Object reset(@PathVariable("username") String username, @RequestBody Reset body) {
        try {
            service.resetPassword(username, body.password());
            audit.record(StpUtil.getLoginIdAsString(), "user:reset-password", "GRANTED", "", username);
            return Map.of("username", username, "reset", true);
        } catch (CommandRejected failure) {
            audit.record(StpUtil.getLoginIdAsString(), "user:reset-password", "DENIED",
                    failure.getMessage(), username);
            throw failure;
        }
    }

    /** 归一化角色串：去空、去重、排序，避免存进库里出现 "a,,b" 或大小写漂移。 */
    private static String normalizeRoles(String roles) {
        if (roles == null || roles.isBlank()) {
            throw new CommandRejected(CommandRejected.Kind.INVALID, "ROLES_REQUIRED");
        }
        Set<String> parsed = Arrays.stream(roles.split(","))
                .map(String::trim)
                .filter(role -> !role.isEmpty())
                .collect(Collectors.toSet());
        if (parsed.isEmpty()) {
            throw new CommandRejected(CommandRejected.Kind.INVALID, "ROLES_REQUIRED");
        }
        return parsed.stream().sorted().collect(Collectors.joining(","));
    }
}
