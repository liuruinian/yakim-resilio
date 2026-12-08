package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.ConsoleUserStore;
import com.yakim.middleware.resilio.controlplane.security.PasswordHasher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 引导管理员用户。
 * <p>
 * 密码只来自环境变量（K8s Secret 派生），**不提供默认密码**——没有密码就不建用户并打 WARN，
 * 而不是悄悄生成一个众所周知的口令。已存在的用户默认不覆盖，只有显式
 * {@code RESILIO_CONSOLE_ADMIN_RESET=true} 才重置，避免每次滚动重启把运维改过的密码打回去。
 */
@Component
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleUserSeeder implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(ConsoleUserSeeder.class);

    private final ConsoleUserStore users;

    public ConsoleUserSeeder(ConsoleUserStore users) {
        this.users = users;
    }

    @Override
    public void run(ApplicationArguments args) {
        String username = env("RESILIO_CONSOLE_ADMIN_USERNAME", "admin");
        String password = env("RESILIO_CONSOLE_ADMIN_PASSWORD", "");
        String roles = env("RESILIO_CONSOLE_ADMIN_ROLES", "development-admin");
        if (password.isBlank()) {
            LOG.warn("未提供 RESILIO_CONSOLE_ADMIN_PASSWORD：管理台不会创建引导用户，也不会回退到默认口令");
            return;
        }
        boolean reset = "true".equalsIgnoreCase(env("RESILIO_CONSOLE_ADMIN_RESET", "false"));
        String hash = PasswordHasher.hash(password);
        if (users.find(username).isEmpty()) {
            users.insertIfAbsent(username, hash, roles);
            LOG.info("已创建管理台引导用户 {}", username);
        } else if (reset) {
            users.updateCredentials(username, hash, roles);
            LOG.warn("已按 RESILIO_CONSOLE_ADMIN_RESET 重置管理台用户 {} 的密码与角色", username);
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
