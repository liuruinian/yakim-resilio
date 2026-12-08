package com.yakim.middleware.resilio.controlplane.domain;

import java.util.Optional;
import java.util.Set;

/**
 * 管理台用户存储端口。
 * <p>
 * domain 只暴露「按用户名查资料」：密码校验由应用层用 {@code PasswordHasher} 完成，
 * 存储层不接触明文密码，也不负责授权判断（角色到操作的反查在 RbacPolicy）。
 */
public interface ConsoleUserStore {

    record ConsoleUser(String username, String passwordHash, Set<String> roles, boolean enabled) { }

    Optional<ConsoleUser> find(String username);

    /** 仅当用户不存在时创建；已存在什么也不做（避免重启覆盖运维改过的密码）。 */
    void insertIfAbsent(String username, String passwordHash, String roles);

    /** 显式重置：仅引导器在 RESILIO_CONSOLE_ADMIN_RESET=true 时调用。 */
    void updateCredentials(String username, String passwordHash, String roles);
}
