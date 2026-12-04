package com.yakim.middleware.resilio.controlplane.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.Principal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 用真实 RSA 密钥对 + 真实 HTTP JWKS 端点作为「测试 IdP」验证整条鉴权链路。
 * <p>
 * 不用替身原因：验签这类逻辑一旦用 mock，测的就只是「我调了 verify」，而不是「错误的签名真的被拒」。
 * 这里所有令牌都是真实签名，JWKS 也真的走一次 HTTP。
 * <p>
 * 局限（必须写清楚）：没有真实 IdP 的发现文档、密钥轮换与多算法协商，因此不代表生产安全已就绪。
 */
class OidcAuthorizerTest {
    private static final String ISSUER = "https://idp.test/realms/resilio";
    private static final String AUDIENCE = "resilio-control-plane";
    private static final String KID = "test-key-1";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static KeyPair keyPair;
    private static TestIdp idp;
    private static JwtVerifier verifier;

    @BeforeAll
    static void startTestIdp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        idp = TestIdp.start(keyPair);
        verifier = new JwtVerifier(ISSUER, AUDIENCE, Duration.ofSeconds(30),
                new CachingJwksProvider(() -> idp.fetch(idp.uri()), Duration.ofMinutes(5), Instant::now));
    }

    @AfterAll
    static void stopTestIdp() {
        if (idp != null) idp.stop();
    }

    @Test
    void acceptsRealSignedTokenAndExtractsRoles() {
        String token = idp.token(claims().put("roles", java.util.List.of("resilio-admin")).build());
        Principal principal = verifier.verify(token, Instant.now());
        assertEquals("user-42", principal.subject());
        assertEquals(Set.of("resilio-admin"), principal.roles());
        assertTrue(!principal.development(), "OIDC 主体不能被标记成开发主体");
    }

    @Test
    void rejectsTamperedPayloadEvenWithOriginalSignature() {
        String token = idp.token(claims().put("roles", java.util.List.of("resilio-admin")).build());
        String[] parts = token.split("\\.");
        Map<String, Object> elevated = claims().put("roles", java.util.List.of("platform-superuser")).build();
        String forged = parts[0] + "." + b64Json(elevated) + "." + parts[2];

        JwtVerifier.JwtRejected rejected = assertThrows(JwtVerifier.JwtRejected.class,
                () -> verifier.verify(forged, Instant.now()));
        assertEquals("BAD_SIGNATURE", rejected.reason(), "改 payload 必须验签失败，否则提权无法被发现");
    }

    @Test
    void rejectsAlgNone() {
        Map<String, Object> header = Map.of("alg", "none", "kid", KID, "typ", "JWT");
        String token = b64Json(header) + "." + b64Json(claims().build()) + ".";
        JwtVerifier.JwtRejected rejected = assertThrows(JwtVerifier.JwtRejected.class,
                () -> verifier.verify(token, Instant.now()));
        assertEquals("UNSUPPORTED_ALG", rejected.reason(), "alg=none 是最经典的验签绕过");
    }

    @Test
    void rejectsWrongIssuerAudienceAndExpiry() throws Exception {
        assertEquals("ISSUER_MISMATCH", verifyReason(idp.signed(claims().put("iss", "https://evil.test").build())));
        assertEquals("AUDIENCE_MISMATCH", verifyReason(idp.signed(claims().put("aud", "other-service").build())));
        assertEquals("TOKEN_EXPIRED", verifyReason(idp.signed(
                claims().put("exp", Instant.now().minusSeconds(120).getEpochSecond()).build())));
        assertEquals("TOKEN_NOT_YET_VALID", verifyReason(idp.signed(
                claims().put("nbf", Instant.now().plusSeconds(600).getEpochSecond()).build())));
        assertEquals("MISSING_EXPIRY", verifyReason(idp.signed(claims().remove("exp").build())));
    }

    @Test
    void rejectsUnknownKeyAndMalformedToken() {
        assertEquals("UNKNOWN_KEY", verifyReason(idp.signed(claims().put("kid", "rotated-out").build())));
        assertEquals("MALFORMED_TOKEN", verifyReason("not-a-jwt"));
    }

    @Test
    void rbacGrantsOnlyDeclaredRolesAndDeniesUndeclaredActions() {
        RbacPolicy policy = RbacPolicy.of(Map.of("release:write", Set.of("resilio-admin")));
        Principal admin = new Principal("u1", Set.of("resilio-admin"), ISSUER, false);
        Principal reader = new Principal("u2", Set.of("resilio-reader"), ISSUER, false);

        assertTrue(policy.permits(admin, "release:write"));
        assertTrue(!policy.permits(reader, "release:write"), "只读角色不得写");
        assertTrue(!policy.permits(admin, "security:rotate"), "未声明的操作必须默认拒绝");
    }

    @Test
    void authorizerSeparatesUntrustedTokenFromInsufficientRole() {
        OidcAuthorizer authorizer = new OidcAuthorizer(verifier,
                RbacPolicy.of(Map.of("release:write", Set.of("resilio-admin"))));

        String adminToken = idp.token(claims().put("roles", java.util.List.of("resilio-admin")).build());
        assertEquals("user-42", authorizer.authorize("Bearer " + adminToken, "release:write").subject());

        // 令牌可信但无权限 → 403，客户端重试无意义
        String readerToken = idp.token(claims().put("roles", java.util.List.of("resilio-reader")).build());
        CommandRejected forbidden = assertThrows(CommandRejected.class,
                () -> authorizer.authorize("Bearer " + readerToken, "release:write"));
        assertEquals(CommandRejected.Kind.FORBIDDEN, forbidden.kind());

        // 令牌不可信 → 401，客户端应重新取令牌
        CommandRejected unauthorized = assertThrows(CommandRejected.class,
                () -> authorizer.authorize("Bearer forged.token.here", "release:write"));
        assertEquals(CommandRejected.Kind.UNAUTHORIZED, unauthorized.kind());
        assertEquals("MALFORMED_HEADER", unauthorized.getMessage());
    }

    @Test
    void eachEndpointDeclaresItsOwnAction() {
        // 只授权 release:write 的角色，必须做不了 quota:write——按端点细分权限的意义就在这里。
        OidcAuthorizer authorizer = new OidcAuthorizer(verifier,
                RbacPolicy.of(Map.of("release:write", Set.of("resilio-admin"))));
        String token = idp.token(claims().put("roles", java.util.List.of("resilio-admin")).build());

        assertEquals("user-42", authorizer.authorize("Bearer " + token, "release:write").subject());
        CommandRejected denied = assertThrows(CommandRejected.class,
                () -> authorizer.authorize("Bearer " + token, "quota:write"));
        assertEquals(CommandRejected.Kind.FORBIDDEN, denied.kind());
        assertEquals("ROLE_REQUIRED", denied.getMessage());
    }

    @Test
    void missingBearerIsRejectedBeforeAnyVerification() {
        OidcAuthorizer authorizer = new OidcAuthorizer(verifier, RbacPolicy.of(Map.of()));
        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> authorizer.authorize("Basic abc", "release:write"));
        assertEquals("BEARER_REQUIRED", rejected.getMessage());
    }

    @Test
    void jwksCacheKeepsLastGoodKeysWhenRefreshFails() {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        String documents = idp.jwksDocument();
        JwksSource flaky = () -> {
            // 第一次成功，之后全部失败：模拟 IdP 抖动。
            if (calls.incrementAndGet() == 1) return documents;
            throw new IllegalStateException("idp unavailable");
        };
        Supplier<Jwks> provider = new CachingJwksProvider(flaky, Duration.ofMinutes(1), now::get);

        assertEquals(1, provider.get().size());
        now.set(now.get().plus(Duration.ofMinutes(2)));   // 缓存过期，触发刷新
        assertEquals(1, provider.get().size(), "刷新失败必须沿用上一次成功的公钥，否则管理面整体 401");
        assertEquals(2, calls.get());
    }

    @Test
    void jwksCacheFailsClosedWhenNoKeyWasEverFetched() {
        Supplier<Jwks> provider = new CachingJwksProvider(() -> {
            throw new IllegalStateException("idp unavailable");
        }, Duration.ofMinutes(1), Instant::now);
        assertThrows(IllegalStateException.class, provider::get, "从未取到公钥时不能放行");
    }

    private static String verifyReason(String token) {
        return assertThrows(JwtVerifier.JwtRejected.class, () -> verifier.verify(token, Instant.now())).reason();
    }

    private static ClaimsBuilder claims() {
        return new ClaimsBuilder();
    }

    private static String b64Json(Map<String, Object> value) {
        try {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(MAPPER.writeValueAsString(value).getBytes(StandardCharsets.UTF_8));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** 顺序可变、可删除字段的声明构建器。 */
    private static final class ClaimsBuilder {
        private final Map<String, Object> values = new LinkedHashMap<>();

        private ClaimsBuilder() {
            values.put("iss", ISSUER);
            values.put("aud", AUDIENCE);
            values.put("sub", "user-42");
            values.put("exp", Instant.now().plusSeconds(600).getEpochSecond());
        }

        private ClaimsBuilder put(String key, Object value) {
            values.put(key, value);
            return this;
        }

        private ClaimsBuilder remove(String key) {
            values.remove(key);
            return this;
        }

        private Map<String, Object> build() {
            return new LinkedHashMap<>(values);
        }
    }

    /** 一个最小可用的测试 IdP：真实签名的令牌 + 真实 HTTP 提供的 JWKS。 */
    private static final class TestIdp {
        private final KeyPair keys;
        private final HttpServer server;

        private TestIdp(KeyPair keys, HttpServer server) {
            this.keys = keys;
            this.server = server;
        }

        static TestIdp start(KeyPair keys) throws Exception {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            TestIdp idp = new TestIdp(keys, server);
            byte[] document = idp.jwksDocument().getBytes(StandardCharsets.UTF_8);
            server.createContext("/jwks", exchange -> {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, document.length);
                exchange.getResponseBody().write(document);
                exchange.close();
            });
            server.start();
            return idp;
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/jwks");
        }

        String fetch(URI ignored) {
            // 只有这里真的走 HTTP：验证能取到并解析真实端点返回的 JWKS。
            try {
                return java.net.http.HttpClient.newHttpClient()
                        .send(java.net.http.HttpRequest.newBuilder(uri()).build(),
                                java.net.http.HttpResponse.BodyHandlers.ofString())
                        .body();
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        void stop() {
            server.stop(0);
        }

        String jwksDocument() {
            var publicKey = (java.security.interfaces.RSAPublicKey) keys.getPublic();
            Map<String, Object> key = new LinkedHashMap<>();
            key.put("kty", "RSA");
            key.put("kid", KID);
            key.put("alg", "RS256");
            key.put("use", "sig");
            key.put("n", b64Url(unsigned(publicKey.getModulus().toByteArray())));
            key.put("e", b64Url(unsigned(publicKey.getPublicExponent().toByteArray())));
            return "{\"keys\":[" + toJson(key) + "]}";
        }

        String token(Map<String, Object> claims) {
            return signed(claims);
        }

        /** 用指定 kid 签名；未提供 kid 时用测试密钥。 */
        String signed(Map<String, Object> claims) {
            String kid = claims.containsKey("kid") ? String.valueOf(claims.remove("kid")) : KID;
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("alg", "RS256");
            header.put("kid", kid);
            header.put("typ", "JWT");
            String signingInput = b64Json(header) + "." + b64Json(claims);
            try {
                Signature signer = Signature.getInstance("SHA256withRSA");
                signer.initSign(keys.getPrivate());
                signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
                return signingInput + "." + b64Url(signer.sign());
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        private static String toJson(Map<String, Object> value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        }

        private static String b64Url(byte[] value) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
        }

        private static byte[] unsigned(byte[] value) {
            return value.length > 1 && value[0] == 0 ? Arrays.copyOfRange(value, 1, value.length) : value;
        }
    }
}
