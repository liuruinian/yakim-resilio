package com.yakim.middleware.resilio.redis;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 共享配额的键布局。同一 quota 的配置键与全部主体状态键必须落在同一个 hash slot，
 * 因此统一使用 {@code {resilio:q:<hash>}} 作为 hash tag；改变 tag 会改变 slot 归属。
 * <p>
 * 主体键使用 HMAC-SHA256 派生：不把手机号、用户 ID 等敏感值直接写入键空间，
 * 也不暴露给运维浏览。轮换密钥会导致全量新桶，必须配套过渡方案，不能静默轮换。
 */
public final class SharedQuotaKeys {
    private static final String PREFIX = "resilio:q:";
    private final SecretKeySpec subjectKey;

    public SharedQuotaKeys(byte[] subjectSecret) {
        if (subjectSecret == null || subjectSecret.length < 32) {
            throw new IllegalArgumentException("subject HMAC 密钥至少 32 字节");
        }
        this.subjectKey = new SecretKeySpec(subjectSecret, "HmacSHA256");
    }

    public static SharedQuotaKeys ofBase64Secret(String base64Secret) {
        if (base64Secret == null || base64Secret.isBlank()) {
            throw new IllegalArgumentException("缺少 subject HMAC 密钥");
        }
        return new SharedQuotaKeys(Base64.getDecoder().decode(base64Secret));
    }

    /** 同一 quota 的 hash tag；只由稳定身份决定。 */
    public String hashTag(SharedQuotaRef ref) {
        return "{" + PREFIX + digestHex(ref.canonical(), 16) + "}";
    }

    public String configKey(SharedQuotaRef ref) {
        return hashTag(ref) + ":cfg";
    }

    public String stateKey(SharedQuotaRef ref, String subject) {
        return hashTag(ref) + ":s:" + subjectDigest(subject);
    }

    /** 主体摘要：HMAC-SHA256 的前 16 字节，长定长且不泄露原值。 */
    String subjectDigest(String subject) {
        if (subject == null || subject.isBlank() || subject.length() > 512) {
            throw new IllegalArgumentException("subject 必须非空且不超过 512 字符");
        }
        return digestHex(subject, 16, subjectKey);
    }

    private static String digestHex(String value, int bytes) {
        return digestHex(value, bytes, null);
    }

    private static String digestHex(String value, int bytes, SecretKeySpec key) {
        try {
            byte[] full;
            if (key == null) {
                full = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            } else {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(key);
                full = mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
            }
            byte[] truncated = new byte[bytes];
            System.arraycopy(full, 0, truncated, 0, bytes);
            return HexFormat.of().formatHex(truncated);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256/HmacSHA256", ex);
        }
    }
}
