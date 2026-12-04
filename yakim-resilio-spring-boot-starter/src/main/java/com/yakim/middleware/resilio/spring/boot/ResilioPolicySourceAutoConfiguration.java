package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.FixedPolicySource;
import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 策略来源装配：与 Web 类型无关，Servlet、WebFlux、Gateway 共用同一来源与同一份配置。
 * 来源必须显式选择，缺少运行期或参数非法时直接启动失败，不做静默兜底。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "resilio.spring", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ResilioSpringProperties.class)
public class ResilioPolicySourceAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public GovernancePolicySource resilioGovernancePolicySource(ResilioSpringProperties properties,
                                                               ObjectProvider<SignedPolicyRuntime> runtimes) {
        return switch (properties.getPolicySource()) {
            case PROPERTIES -> {
                var guards = properties.buildGuards();
                if (guards.isEmpty()) {
                    throw new IllegalStateException("policy-source=properties 需要至少一条 resilio.spring.policies 配置");
                }
                yield FixedPolicySource.of(guards);
            }
            case SIGNED_SNAPSHOT -> {
                var runtime = runtimes.getIfAvailable();
                if (runtime == null) {
                    throw new IllegalStateException("policy-source=signed-snapshot 需要 SignedPolicyRuntime Bean");
                }
                // 资源集合由当前签名快照决定，不再需要单一 resource-key。
                yield new SignedSnapshotPolicySource(runtime);
            }
        };
    }
}
