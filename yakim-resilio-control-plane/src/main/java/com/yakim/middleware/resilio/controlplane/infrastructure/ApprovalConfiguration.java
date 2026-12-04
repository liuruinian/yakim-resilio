package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.app.ApprovalService;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalStore;
import com.yakim.middleware.resilio.controlplane.domain.AuditStore;
import com.yakim.middleware.resilio.controlplane.domain.ReleaseApprovalGate;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * 审批装配。默认关闭：既有本地联调与验收流程不因为「多了一张表」而改变行为。
 * <p>
 * 自审开关默认 false，并且必须显式写成属性才能打开——不提供环境变量以外的隐式开关。
 */
@Configuration
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.approval", name = "enabled", havingValue = "true")
public class ApprovalConfiguration {

    @Bean
    public ApprovalStore approvalStore(ApprovalMapper mapper) {
        return new ApprovalJdbcStore(mapper);
    }

    @Bean
    public ApprovalService approvalService(ApprovalStore store, AuditStore audit,
                                           @Value("${resilio.approval.allow-self-approval:false}") boolean allowSelf,
                                           @Value("${resilio.approval.ttl:PT24H}") Duration ttl) {
        return new ApprovalService(store, audit, allowSelf, ttl);
    }

    @Bean
    public com.yakim.middleware.resilio.controlplane.app.AuditExportService auditExportService(
            SecurityAuditMapper mapper) {
        return new com.yakim.middleware.resilio.controlplane.app.AuditExportService(mapper);
    }

    /**
     * 发布前置闸门。默认**不**注册：审批开启但未要求强制前置时，发布行为与以前一致。
     * 要把审批变成发版硬置，需同时开启 {@code resilio.approval.enforce-release=true}。
     */
    @Bean
    @ConditionalOnProperty(prefix = "resilio.approval", name = "enforce-release", havingValue = "true")
    public ReleaseApprovalGate releaseApprovalGate(ApprovalMapper mapper) {
        return new JdbcReleaseApprovalGate(mapper);
    }
}
