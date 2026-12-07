package com.yakim.middleware.resilio.controlplane.security;

import com.yakim.middleware.resilio.controlplane.domain.AdminAuthorizer;
import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import com.yakim.middleware.resilio.controlplane.domain.LocalIntegration;
import com.yakim.middleware.resilio.controlplane.domain.ReleaseStore;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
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

    /**
     * 授权表本身必须是独立 bean：管理台会话（无论 security 是否开启）也要用它。
     * 之前它只在 OIDC 分支里被 new 出来，默认配置下管理台一开就因找不到 bean 启动失败。
     */
    @Bean
    @ConditionalOnMissingBean
    public RbacPolicy rbacPolicy(
            @Value("${resilio.security.actions:release:write}") String actions,
            @Value("${resilio.security.roles:resilio-admin}") String roles) {
        Set<String> allowedRoles = Arrays.stream(roles.split(","))
                .map(String::trim).filter(role -> !role.isEmpty()).collect(Collectors.toSet());
        if (allowedRoles.isEmpty()) throw new IllegalStateException("resilio.security.roles 不能为空");
        Map<String, Set<String>> table = new LinkedHashMap<>();
        for (String action : actions.split(",")) {
            if (!action.isBlank()) table.put(action.trim(), allowedRoles);
        }
        if (table.isEmpty()) throw new IllegalStateException("resilio.security.actions 不能为空");
        return RbacPolicy.of(table);
    }

    @Bean
    @ConditionalOnProperty(prefix = "resilio.security", name = "enabled", havingValue = "false", matchIfMissing = true)
    public AdminAuthorizer staticAdminAuthorizer(LocalIntegration settings, ReleaseStore store, AuditStore audit,
                                                 @Value("${resilio.reviewer-token:}") String reviewerToken) {
        return new AuditingAdminAuthorizer(new StaticAdminAuthorizer(settings.adminToken(), settings.appToken(),
                reviewerToken, tokenHash -> store.session((String) tokenHash)), audit);
    }

    /**
     * 审批开关的自洽校验。刻意放在本配置里（不带 approval.enabled 条件），
     * 否则「只开了 enforce-release」这种情况永远检查不到。
     */
    @Bean
    public ApprovalRolloutCheck approvalRolloutCheck(
            @Value("${resilio.approval.enabled:false}") boolean approvalEnabled,
            @Value("${resilio.approval.enforce-release:false}") boolean enforceRelease) {
        ApprovalRolloutCheck.validate(approvalEnabled, enforceRelease);
        return new ApprovalRolloutCheck();
    }

    @Bean
    @ConditionalOnProperty(prefix = "resilio.security", name = "enabled", havingValue = "true")
    public AdminAuthorizer oidcAdminAuthorizer(
            @Value("${resilio.security.issuer}") String issuer,
            @Value("${resilio.security.audience}") String audience,
            @Value("${resilio.security.jwks-uri}") String jwksUri,
            RbacPolicy policy,
            AuditStore audit) {
        JwksSource source = new HttpJwksSource(URI.create(jwksUri));
        // 5 分钟刷新一次 JWKS：既能让轮换生效，又不会让每个请求都去请求 IdP。
        var provider = new CachingJwksProvider(source, Duration.ofMinutes(5), Instant::now);
        JwtVerifier verifier = new JwtVerifier(issuer, audience, Duration.ofSeconds(30), provider);
        return new AuditingAdminAuthorizer(new OidcAuthorizer(verifier, policy), audit);
    }
}
