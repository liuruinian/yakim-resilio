package com.yakim.middleware.resilio.controlplane.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * OIDC 访问令牌验签（RS256）。
 * <p>
 * 刻意只支持 RS256 并在验签前就固定算法：允许令牌头里的 alg 决定验签方式，
 * 等于给出 {@code alg=none} 与 HS256 密钥混淆两类经典绕过。
 * <p>
 * 校验项：签名、iss、aud、exp、nbf、sub 非空。不校验 scope —— 授权由 {@link RbacPolicy} 负责。
 */
public final class JwtVerifier {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final String issuer;
    private final String audience;
    private final Duration clockSkew;
    private final Supplier<Jwks> jwks;

    public JwtVerifier(String issuer, String audience, Duration clockSkew, Supplier<Jwks> jwks) {
        if (issuer == null || issuer.isBlank()) throw new IllegalArgumentException("issuer 不能为空");
        if (audience == null || audience.isBlank()) throw new IllegalArgumentException("audience 不能为空");
        this.issuer = issuer;
        this.audience = audience;
        this.clockSkew = clockSkew == null ? Duration.ZERO : clockSkew;
        this.jwks = jwks;
    }

    public Principal verify(String token, Instant now) {
        // -1 保留尾部空串：alg=none 的令牌第三段为空，丢掉它就会误报 MALFORMED_TOKEN。
        String[] parts = token == null ? new String[0] : token.split("\\.", -1);
        if (parts.length != 3) throw new JwtRejected("MALFORMED_TOKEN");

        JsonNode header = parse(parts[0], "MALFORMED_HEADER");
        if (!"RS256".equals(text(header, "alg"))) {
            // 不能「按 alg 走对应算法」，只能拒绝。
            throw new JwtRejected("UNSUPPORTED_ALG");
        }
        PublicKey key = jwks.get().keyFor(text(header, "kid"));
        if (key == null) throw new JwtRejected("UNKNOWN_KEY");
        verifySignature(key, parts[0] + "." + parts[1], parts[2]);

        JsonNode claims = parse(parts[1], "MALFORMED_PAYLOAD");
        if (!issuer.equals(text(claims, "iss"))) throw new JwtRejected("ISSUER_MISMATCH");
        if (!audienceMatches(claims.get("aud"))) throw new JwtRejected("AUDIENCE_MISMATCH");

        long exp = claims.path("exp").asLong(0);
        if (exp == 0) throw new JwtRejected("MISSING_EXPIRY");
        if (now.minus(clockSkew).getEpochSecond() >= exp) throw new JwtRejected("TOKEN_EXPIRED");
        long nbf = claims.path("nbf").asLong(0);
        if (nbf > 0 && now.plus(clockSkew).getEpochSecond() < nbf) throw new JwtRejected("TOKEN_NOT_YET_VALID");

        String subject = text(claims, "sub");
        if (subject == null || subject.isBlank()) throw new JwtRejected("MISSING_SUBJECT");
        return new Principal(subject, roles(claims), issuer, false);
    }

    private static Set<String> roles(JsonNode claims) {
        Set<String> roles = new LinkedHashSet<>();
        JsonNode array = claims.get("roles");
        if (array != null && array.isArray()) {
            array.forEach(node -> {
                if (node.isTextual() && !node.asText().isBlank()) roles.add(node.asText());
            });
        }
        // 只认 roles 声明，不把 scope 当角色：scope 与角色混用会让权限面失控。
        return roles;
    }

    private boolean audienceMatches(JsonNode aud) {
        if (aud == null || aud.isNull()) return false;
        if (aud.isTextual()) return audience.equals(aud.asText());
        if (aud.isArray()) {
            for (JsonNode node : aud) {
                if (audience.equals(node.asText())) return true;
            }
        }
        return false;
    }

    private static void verifySignature(PublicKey key, String signingInput, String signature) {
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            if (!verifier.verify(Jwks.decode(signature))) throw new JwtRejected("BAD_SIGNATURE");
        } catch (JwtRejected rejected) {
            throw rejected;
        } catch (GeneralSecurityException failure) {
            throw new JwtRejected("SIGNATURE_ERROR");
        }
    }

    private static JsonNode parse(String segment, String reason) {
        try {
            return MAPPER.readTree(Jwks.decode(segment));
        } catch (Exception failure) {
            throw new JwtRejected(reason);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    /** 验签或声明校验失败；reason 是稳定码，不含令牌内容。 */
    public static final class JwtRejected extends RuntimeException {
        private final String reason;

        public JwtRejected(String reason) {
            super(reason);
            this.reason = reason;
        }

        public String reason() {
            return reason;
        }
    }
}
