package com.yakim.middleware.resilio.controlplane.security;

import com.yakim.middleware.resilio.controlplane.domain.AdminAuthorizer;
import com.yakim.middleware.resilio.controlplane.domain.LocalIntegration;
import com.yakim.middleware.resilio.controlplane.domain.ReleaseStore;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * 管理面鉴权装配。
 * <p>
 * 默认沿用静态开发令牌（与既有验收行为完全一致）；只有显式设置
 * {@code resilio.security.enabled=true} 才切到 OIDC + RBAC，且此时 issuer / audience / jwks-uri
 * 缺一个就启动失败——半配置的鉴权比没有鉴权更危险。
 */
@Configuration
@Profile("local-integration")
public class SecurityConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "resilio.security", name = "enabled", havingValue = "false", matchIfMissing = true)
    public AdminAuthorizer staticAdminAuthorizer(LocalIntegration settings, ReleaseStore store) {
        return new StaticAdminAuthorizer(settings.adminToken(), settings.appToken(),
                tokenHash -> store.session((String) tokenHash));
    }

    @Bean
    @ConditionalOnProperty(prefix = "resilio.security", name = "enabled", havingValue = "true")
    public AdminAuthorizer oidcAdminAuthorizer(
            @Value("${resilio.security.issuer}") String issuer,
            @Value("${resilio.security.audience}") String audience,
            @Value("${resilio.security.jwks-uri}") String jwksUri,
            @Value("${resilio.security.action:release:write}") String action,
            @Value("${resilio.security.roles:resilio-admin}") String roles) {
        JwksSource source = new HttpJwksSource(URI.create(jwksUri));
        // 5 分钟刷新一次 JWKS：既能让轮换生效，又不会让每个请求都去请求 IdP。
        var provider = new CachingJwksProvider(source, Duration.ofMinutes(5), Instant::now);
        JwtVerifier verifier = new JwtVerifier(issuer, audience, Duration.ofSeconds(30), provider);
        Set<String> allowedRoles = Arrays.stream(roles.split(","))
                .map(String::trim).filter(role -> !role.isEmpty()).collect(Collectors.toSet());
        if (allowedRoles.isEmpty()) throw new IllegalStateException("resilio.security.roles 不能为空");
        return new OidcAuthorizer(verifier, RbacPolicy.of(Map.of(action, allowedRoles)), action);
    }
}
