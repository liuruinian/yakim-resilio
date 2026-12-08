package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.app.ConsoleUserService;
import com.yakim.middleware.resilio.controlplane.domain.ConsoleUserStore;
import com.yakim.middleware.resilio.controlplane.security.PasswordHasher;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ConsoleUserServiceTest {

    private static ConsoleUserStore storeWith(ConsoleUserStore.ConsoleUser user) {
        return new ConsoleUserStore() {
            @Override
            public Optional<ConsoleUser> find(String username) {
                return user != null && user.username().equals(username) ? Optional.of(user) : Optional.empty();
            }

            @Override
            public void insertIfAbsent(String username, String passwordHash, String roles) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void updateCredentials(String username, String passwordHash, String roles) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    void authenticatesWithMatchingPassword() {
        var user = new ConsoleUserStore.ConsoleUser("admin",
                PasswordHasher.hash("pass-1"), Set.of("development-admin"), true);
        var service = new ConsoleUserService(storeWith(user));

        var result = service.authenticate("admin", "pass-1");
        assertTrue(result.isPresent());
        assertEquals(Set.of("development-admin"), result.get().roles());
    }

    @Test
    void wrongPasswordUnknownUserAndDisabledAccountAllFail() {
        var disabled = new ConsoleUserStore.ConsoleUser("off",
                PasswordHasher.hash("pass"), Set.of("development-admin"), false);
        var service = new ConsoleUserService(storeWith(disabled));

        assertTrue(service.authenticate("off", "pass").isEmpty(), "禁用账号必须拒绝，即便密码正确");
        assertTrue(service.authenticate("ghost", "pass").isEmpty());
        assertTrue(service.authenticate("admin", "wrong").isEmpty());
        assertTrue(service.authenticate("", "pass").isEmpty());
        assertTrue(service.authenticate("admin", "").isEmpty());
    }
}
