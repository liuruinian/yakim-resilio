package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.ConsoleUserStore;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 用户存储的 JDBC 实现；角色以逗号分隔存在一行里，数量极少不值得单独建表。 */
@Component
@Profile("local-integration")
public class JdbcConsoleUserStore implements ConsoleUserStore {

    private final ConsoleUserMapper mapper;

    public JdbcConsoleUserStore(ConsoleUserMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public Optional<ConsoleUser> find(String username) {
        if (username == null || username.isBlank()) return Optional.empty();
        Map<String, Object> row = mapper.find(username);
        if (row == null) return Optional.empty();
        return Optional.of(new ConsoleUser(
                String.valueOf(row.get("username")),
                String.valueOf(row.get("password_hash")),
                parseRoles(row.get("roles")),
                Boolean.TRUE.equals(row.get("enabled"))));
    }

    private static Set<String> parseRoles(Object raw) {
        String value = raw == null ? "" : String.valueOf(raw);
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(role -> !role.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    public void insertIfAbsent(String username, String passwordHash, String roles) {
        mapper.insertIfAbsent(username, passwordHash, roles);
    }

    @Override
    public void updateCredentials(String username, String passwordHash, String roles) {
        mapper.updateCredentials(username, passwordHash, roles);
    }

    @Override
    public void updateMeta(String username, String roles, boolean enabled) {
        mapper.updateMeta(username, roles, enabled);
    }

    @Override
    public List<ConsoleUser> list() {
        return mapper.listAll().stream()
                .map(row -> new ConsoleUser(
                        String.valueOf(row.get("username")),
                        String.valueOf(row.get("password_hash")),
                        parseRoles(row.get("roles")),
                        Boolean.TRUE.equals(row.get("enabled"))))
                .toList();
    }
}
