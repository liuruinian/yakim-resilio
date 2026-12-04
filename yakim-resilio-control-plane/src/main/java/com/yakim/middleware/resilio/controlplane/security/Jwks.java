package com.yakim.middleware.resilio.controlplane.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * JWKS 公钥集。只接受 RSA 且（若声明了 alg）必须为 RS256：
 * 允许 HS* 或 none 的密钥集等于把验签强度交给令牌作者决定。
 */
public final class Jwks {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final Map<String, PublicKey> keys;

    private Jwks(Map<String, PublicKey> keys) {
        this.keys = Map.copyOf(keys);
    }

    public static Jwks parse(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode list = root.get("keys");
            if (list == null || !list.isArray() || list.isEmpty()) {
                throw new IllegalArgumentException("JWKS 为空或缺少 keys 数组");
            }
            Map<String, PublicKey> parsed = new LinkedHashMap<>();
            for (JsonNode key : list) {
                String kty = text(key, "kty");
                if (!"RSA".equals(kty)) continue;
                String alg = text(key, "alg");
                if (alg != null && !"RS256".equals(alg)) continue;
                String kid = text(key, "kid");
                if (kid == null || kid.isBlank()) continue;
                parsed.put(kid, rsaKey(text(key, "n"), text(key, "e")));
            }
            if (parsed.isEmpty()) throw new IllegalArgumentException("JWKS 中没有可用的 RS256 公钥");
            return new Jwks(parsed);
        } catch (IllegalArgumentException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalArgumentException("JWKS 解析失败", failure);
        }
    }

    /** kid 为空时只在密钥唯一的情况下取值，避免多密钥环境下静默选错。 */
    public PublicKey keyFor(String kid) {
        if (kid != null && !kid.isBlank()) return keys.get(kid);
        return keys.size() == 1 ? keys.values().iterator().next() : null;
    }

    public int size() {
        return keys.size();
    }

    private static PublicKey rsaKey(String modulus, String exponent) throws GeneralSecurityException {
        if (modulus == null || exponent == null) throw new IllegalArgumentException("JWKS 公钥缺少 n 或 e");
        BigInteger n = new BigInteger(1, decode(modulus));
        BigInteger e = new BigInteger(1, decode(exponent));
        return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e));
    }

    /** JWT/JWKS 使用无填充的 base64url；JDK 解码器要求补齐，这里统一补。 */
    static byte[] decode(String value) {
        int remainder = value.length() % 4;
        String padded = remainder == 0 ? value : value + "=".repeat(4 - remainder);
        return Base64.getUrlDecoder().decode(padded);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    public static Optional<Jwks> tryParse(String json) {
        try {
            return Optional.of(parse(json));
        } catch (RuntimeException failure) {
            return Optional.empty();
        }
    }
}
