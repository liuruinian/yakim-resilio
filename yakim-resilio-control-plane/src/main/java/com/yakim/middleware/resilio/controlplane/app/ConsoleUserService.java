package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.ConsoleUserStore;
import com.yakim.middleware.resilio.controlplane.security.PasswordHasher;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

/**
 * 用户名/密码登录。
 * <p>
 * 认证失败一律返回空——不区分「用户不存在」与「密码错误」，也不在这里抛异常：
 * 具体错误码由适配层统一给出，避免把账号枚举能力带给调用方。
 */
@Service
@Profile("local-integration")
public class ConsoleUserService {

    public record Authenticated(String subject, Set<String> roles) { }

    private final ConsoleUserStore users;

    public ConsoleUserService(ConsoleUserStore users) {
        this.users = users;
    }

    public Optional<Authenticated> authenticate(String username, String password) {
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            return Optional.empty();
        }
        return users.find(username.trim())
                .filter(user -> user.enabled())
                .filter(user -> PasswordHasher.verify(password, user.passwordHash()))
                .map(user -> new Authenticated(user.username(), user.roles()));
    }
}
