package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.app.ConsoleUserService;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.ConsoleUserStore;
import com.yakim.middleware.resilio.controlplane.domain.LoginAttemptStore;
import com.yakim.middleware.resilio.controlplane.security.PasswordHasher;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ConsoleUserServiceTest {

    /** 只够用的小实现：记录写回，便于断言「透明升级」真的落库。 */
    private static final class Store implements ConsoleUserStore {
        private final Map<String, ConsoleUser> rows = new HashMap<>();
        private final AtomicReference<String> updatedHash = new AtomicReference<>();

        void put(ConsoleUser user) {
            rows.put(user.username(), user);
        }

        @Override
        public Optional<ConsoleUser> find(String username) {
            return Optional.ofNullable(rows.get(username));
        }

        @Override
        public List<ConsoleUser> list() {
            return List.copyOf(rows.values());
        }

        @Override
        public void insertIfAbsent(String username, String passwordHash, String roles) {
            rows.putIfAbsent(username, new ConsoleUser(username, passwordHash,
                    Set.of(roles.split(",")), true));
        }

        @Override
        public void updateCredentials(String username, String passwordHash, String roles) {
            updatedHash.set(passwordHash);
            ConsoleUser old = rows.get(username);
            rows.put(username, new ConsoleUser(username, passwordHash, old == null ? Set.of() : old.roles(), true));
        }

        @Override
        public void updateMeta(String username, String roles, boolean enabled) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class Attempts implements LoginAttemptStore {
        private final Map<String, Integer> counts = new HashMap<>();

        @Override
        public int current(String username) {
            return counts.getOrDefault(username, 0);
        }

        @Override
        public int recordFailure(String username, int windowSeconds) {
            return counts.merge(username, 1, Integer::sum);
        }

        @Override
        public void clear(String username) {
            counts.remove(username);
        }
    }

    @Test
    void authenticatesAndClearsFailures() {
        Store store = new Store();
        Attempts attempts = new Attempts();
        store.put(new ConsoleUserStore.ConsoleUser("admin",
                PasswordHasher.hash("pass-123456"), Set.of("development-admin"), true));
        var service = new ConsoleUserService(store, attempts);

        var result = service.authenticate("admin", "pass-123456", "10.0.0.1");
        assertTrue(result.isPresent());
        assertEquals(0, attempts.current("user:admin"));
        assertEquals(0, attempts.current("ip:10.0.0.1"), "成功登录应同时清掉 IP 计数");
        assertTrue(PasswordHasher.needsUpgrade(store.updatedHash.get()) == false,
                "当前强度散列不应被重写");
    }

    @Test
    void fiveFailuresLockTheAccountWithinTheWindow() {
        Store store = new Store();
        Attempts attempts = new Attempts();
        store.put(new ConsoleUserStore.ConsoleUser("admin",
                PasswordHasher.hash("pass-123456"), Set.of("development-admin"), true));
        var service = new ConsoleUserService(store, attempts);

        for (int i = 0; i < ConsoleUserService.MAX_FAILURES; i++) {
            assertTrue(service.authenticate("admin", "wrong", "10.0.0.1").isEmpty());
        }
        // 第 6 次不再比对密码，直接 429——否则限速形同虚设。
        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> service.authenticate("admin", "pass-123456", "10.0.0.1"));
        assertEquals(CommandRejected.Kind.RATE_LIMITED, rejected.kind());
    }

    @Test
    void randomUsernamesFromOneAddressStillHitTheIpLimit() {
        Store store = new Store();
        Attempts attempts = new Attempts();
        var service = new ConsoleUserService(store, attempts);

        // 换着用户名试：用户维度各自只有 1 次，但如果只按用户计就永远锁不住。
        for (int i = 0; i < ConsoleUserService.MAX_IP_FAILURES; i++) {
            assertTrue(service.authenticate("bot-" + i, "wrong", "10.9.9.9").isEmpty());
        }
        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> service.authenticate("another-name", "wrong", "10.9.9.9"));
        assertEquals(CommandRejected.Kind.RATE_LIMITED, rejected.kind());
    }

    @Test
    void oldStrengthHashIsUpgradedTransparentlyOnLogin() {
        Store store = new Store();
        Attempts attempts = new Attempts();
        String oldHash = PasswordHasher.hash("pass-123456", 100_000);
        assertTrue(PasswordHasher.needsUpgrade(oldHash), "100k 强度必须被判为落后");
        store.put(new ConsoleUserStore.ConsoleUser("admin", oldHash, Set.of("development-admin"), true));
        var service = new ConsoleUserService(store, attempts);

        assertTrue(service.authenticate("admin", "pass-123456").isPresent());
        String upgraded = store.updatedHash.get();
        assertTrue(upgraded != null && !PasswordHasher.needsUpgrade(upgraded),
                "登录成功后应按当前强度重算散列");
        assertTrue(PasswordHasher.verify("pass-123456", upgraded), "重算后原密码仍能登录");
    }

    @Test
    void changePasswordRequiresOldPasswordAndNewPolicy() {
        Store store = new Store();
        Attempts attempts = new Attempts();
        store.put(new ConsoleUserStore.ConsoleUser("admin",
                PasswordHasher.hash("old-pass-123"), Set.of("development-admin"), true));
        var service = new ConsoleUserService(store, attempts);

        assertThrows(CommandRejected.class, () -> service.changePassword("admin", "wrong", "new-pass-123"));
        assertThrows(CommandRejected.class, () -> service.changePassword("admin", "old-pass-123", "short"));
        assertThrows(CommandRejected.class, () -> service.changePassword("admin", "old-pass-123", "old-pass-123"),
                "新旧密码相同应被拒");
        service.changePassword("admin", "old-pass-123", "new-pass-123");
        assertTrue(PasswordHasher.verify("new-pass-123", store.updatedHash.get()));
    }
}
