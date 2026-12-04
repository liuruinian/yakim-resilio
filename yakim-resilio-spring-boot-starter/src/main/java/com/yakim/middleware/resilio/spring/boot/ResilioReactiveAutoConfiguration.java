package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.webflux.GovernedWebFilter;
import com.yakim.middleware.resilio.webflux.SharedQuotaBinding;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

/**
 * 响应式（WebFlux）装配：只在 REACTIVE 应用与 webflux 在类路径时生效。
 * 资源键来自 {@code resilio.spring.reactive.route-resources}，只匹配路由模板，不使用原始 URI。
 */
@AutoConfiguration(after = ResilioPolicySourceAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
@ConditionalOnClass(name = "org.springframework.web.server.WebFilter")
@ConditionalOnProperty(prefix = "resilio.spring", name = "enabled", havingValue = "true")
public class ResilioReactiveAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public GovernedWebFilter resilioGovernedWebFilter(GovernancePolicySource source,
                                                      ResilioSpringProperties properties,
                                                      ObjectProvider<SharedQuotaBinding> quota) {
        return new GovernedWebFilter(source, properties.isFailOnMissingPolicy(),
                properties.getReactive().getRouteResources(), quota.getIfAvailable());
    }
}
