package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.ConsoleUserStore;
import com.yakim.middleware.resilio.controlplane.domain.LoginAttemptStore;
import com.yakim.middleware.resilio.controlplane.security.PasswordHasher;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/**
 * 用户名/密码登录、改密与账号管理。
 * <p>
 * 三条安全不变量：
 * <ol>
 *   <li>认证失败不区分「用户不存在 / 密码错」——不给账号枚举能力；</li>
 *   <li>连续失败达到阈值直接 429，计数在多副本共享（Redis），窗口固定不续期；</li>
 *   <li>散列强度升级在登录成功后透明重算：老用户无感、不强制改密。</li>
 * </ol>
 */
@Service
@Profile("local-integration")
public class ConsoleUserService {

    public static final int MAX_FAILURES = 5;
    public static final int MAX_IP_FAILURES = 20;
    public static final int FAILURE_WINDOW_SECONDS = 300;
    public static final int MIN_PASSWORD_LENGTH = 10;

    public record Authenticated(String subject, Set<String> roles) { }

    private final ConsoleUserStore users;
    private final LoginAttemptStore attempts;

    public ConsoleUserService(ConsoleUserStore users, LoginAttemptStore attempts) {
        this.users = users;
        this.attempts = attempts;
    }

    public Optional<Authenticated> authenticate(String username, String password, String clientIp) {
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            return Optional.empty();
        }
        String name = username.trim();
        String userKey = "user:" + name;
        String ipKey = clientIp == null || clientIp.isBlank() ? null : "ip:" + clientIp;
        // 双维度限速：只按用户计，换个用户名就能绕开；只按 IP 计，共享出口会互相误伤。
        if (attempts.current(userKey) >= MAX_FAILURES
                || (ipKey != null && attempts.current(ipKey) >= MAX_IP_FAILURES)) {
            // 不提示还剩多少次——那等于告诉攻击者窗口边界。
            throw new CommandRejected(CommandRejected.Kind.RATE_LIMITED, "TOO_MANY_ATTEMPTS");
        }
        Optional<ConsoleUserStore.ConsoleUser> matched = users.find(name)
                .filter(user -> user.enabled())
                .filter(user -> PasswordHasher.verify(password, user.passwordHash()));
        if (matched.isEmpty()) {
            attempts.recordFailure(userKey, FAILURE_WINDOW_SECONDS);
            if (ipKey != null) attempts.recordFailure(ipKey, FAILURE_WINDOW_SECONDS);
            return Optional.empty();
        }
        ConsoleUserStore.ConsoleUser user = matched.get();
        attempts.clear(userKey);
        if (ipKey != null) attempts.clear(ipKey);
        if (PasswordHasher.needsUpgrade(user.passwordHash())) {
            // 强度提升后老用户首次登录自动重算，代价只有这一次登录。
            users.updateCredentials(user.username(), PasswordHasher.hash(password), join(user.roles()));
        }
        return Optional.of(new Authenticated(user.username(), user.roles()));
    }

    /** 兼容旧调用点：没有来源地址时只按用户维度限速。 */
    public Optional<Authenticated> authenticate(String username, String password) {
        return authenticate(username, password, null);
    }

    /** 自助改密：必须验旧密码，新密码不得与旧密码相同。 */
    public void changePassword(String username, String oldPassword, String newPassword) {
        requirePasswordPolicy(newPassword);
        ConsoleUserStore.ConsoleUser user = users.find(username)
                .orElseThrow(() -> new CommandRejected(CommandRejected.Kind.UNAUTHORIZED, "INVALID_CREDENTIAL"));
        if (!PasswordHasher.verify(oldPassword, user.passwordHash())) {
            throw new CommandRejected(CommandRejected.Kind.UNAUTHORIZED, "INVALID_CREDENTIAL");
        }
        if (PasswordHasher.verify(newPassword, user.passwordHash())) {
            throw new CommandRejected(CommandRejected.Kind.INVALID, "PASSWORD_UNCHANGED");
        }
        users.updateCredentials(user.username(), PasswordHasher.hash(newPassword), join(user.roles()));
        attempts.clear("user:" + username);
    }

    public void resetPassword(String username, String newPassword) {
        requirePasswordPolicy(newPassword);
        ConsoleUserStore.ConsoleUser user = users.find(username)
                .orElseThrow(() -> new CommandRejected(CommandRejected.Kind.NOT_FOUND, "USER_NOT_FOUND"));
        users.updateCredentials(username, PasswordHasher.hash(newPassword), join(user.roles()));
        attempts.clear("user:" + username);
    }

    public static void requirePasswordPolicy(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new CommandRejected(CommandRejected.Kind.INVALID, "PASSWORD_TOO_SHORT");
        }
    }

    private static String join(Set<String> roles) {
        return roles.stream().sorted().collect(Collectors.joining(","));
    }
}
