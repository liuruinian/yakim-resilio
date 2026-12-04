package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.gateway.GovernedGlobalFilter;
import com.yakim.middleware.resilio.webflux.SharedQuotaBinding;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

/**
 * Spring Cloud Gateway 装配：以 routeId 为稳定资源键，只治理显式列入的路由。
 * 未列入 {@code resilio.spring.gateway.route-resources} 的路由不会被默认拒绝。
 */
@AutoConfiguration(after = ResilioPolicySourceAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnClass(name = "org.springframework.cloud.gateway.filter.GlobalFilter")
@ConditionalOnProperty(prefix = "resilio.spring", name = "enabled", havingValue = "true")
public class ResilioGatewayAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public GovernedGlobalFilter resilioGovernedGlobalFilter(GovernancePolicySource source,
                                                            ResilioSpringProperties properties,
                                                            ObjectProvider<SharedQuotaBinding> quota) {
        return new GovernedGlobalFilter(source, properties.isFailOnMissingPolicy(),
                properties.getGateway().getRouteResources(), quota.getIfAvailable());
    }
}
