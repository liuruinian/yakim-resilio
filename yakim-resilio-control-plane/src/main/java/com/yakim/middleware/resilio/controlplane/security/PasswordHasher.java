package com.yakim.middleware.resilio.controlplane.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * 管理台密码散列：PBKDF2-HMAC-SHA256，随机盐，逐用户存储。
 * <p>
 * 刻意不引入 Spring Security：只为 BCrypt 引入一整条安全栈不划算，而且会让控制面多一条
 * 需要维护的依赖链。格式 {@code pbkdf2$<iterations>$<saltB64>$<hashB64>}——
 * 迭代次数写进散列本身，因此**提升强度不需要强制所有人改密**：
 * 老散列照旧可校验，用户下次登录时按当前强度重算（{@link #needsUpgrade}）。
 */
public final class PasswordHasher {
    private static final String PREFIX = "pbkdf2";
    private static final int DEFAULT_ITERATIONS = 210_000;
    private static final int MIN_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 2_000_000;
    private static final int KEY_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordHasher() {
    }

    /** 当前强度：可用 RESILIO_PASSWORD_ITERATIONS 调整，但有上下限，避免配错把登录拖死或削薄。 */
    public static int currentIterations() {
        String raw = System.getenv("RESILIO_PASSWORD_ITERATIONS");
        if (raw == null || raw.isBlank()) return DEFAULT_ITERATIONS;
        try {
            int value = Integer.parseInt(raw.trim());
            return Math.max(MIN_ITERATIONS, Math.min(MAX_ITERATIONS, value));
        } catch (NumberFormatException invalid) {
            return DEFAULT_ITERATIONS;
        }
    }

    public static String hash(String password) {
        return hash(password, currentIterations());
    }

    /** 指定强度散列：升级路径与测试需要构造「旧强度」散列来验证透明重算。 */
    public static String hash(String password, int iterations) {
        if (password == null || password.isBlank()) {
            throw new IllegalArgumentException("密码不能为空");
        }
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] derived = pbkdf2(password, salt, iterations, KEY_BITS);
        return PREFIX + "$" + iterations + "$"
                + Base64.getEncoder().encodeToString(salt) + "$"
                + Base64.getEncoder().encodeToString(derived);
    }

    /**
     * 校验。格式不合法、算法不符、密码错误一律返回 false——不区分原因，
     * 避免把「用户是否存在」编码进时间差或错误码。
     */
    public static boolean verify(String password, String stored) {
        if (password == null || stored == null) return false;
        String[] parts = stored.split("\\$");
        if (parts.length != 4 || !PREFIX.equals(parts[0])) return false;
        try {
            int iterations = Integer.parseInt(parts[1]);
            if (iterations <= 0) return false;
            byte[] salt = Base64.getDecoder().decode(parts[2]);
            byte[] expected = Base64.getDecoder().decode(parts[3]);
            byte[] actual = pbkdf2(password, salt, iterations, expected.length * 8);
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** 该散列是否落后于当前强度；调用方在登录成功后用它做透明重算。 */
    public static boolean needsUpgrade(String stored) {
        if (stored == null) return false;
        String[] parts = stored.split("\\$");
        if (parts.length != 4 || !PREFIX.equals(parts[0])) return false;
        try {
            return Integer.parseInt(parts[1]) < currentIterations();
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    private static byte[] pbkdf2(String password, byte[] salt, int iterations, int keyBits) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, keyBits);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
                    .getEncoded();
        } catch (GeneralSecurityException unsupported) {
            throw new IllegalStateException("运行环境不支持 PBKDF2WithHmacSHA256", unsupported);
        } finally {
            spec.clearPassword();
        }
    }

    /** 供测试与引导期使用：把明文编码成 UTF-8 字节前做一次长度上限检查。 */
    public static int byteLength(String password) {
        return password == null ? 0 : password.getBytes(StandardCharsets.UTF_8).length;
    }
}
