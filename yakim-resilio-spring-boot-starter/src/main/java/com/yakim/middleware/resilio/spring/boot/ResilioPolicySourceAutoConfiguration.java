package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.FixedPolicySource;
import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * 策略来源装配：与 Web 类型无关，Servlet、WebFlux、Gateway 共用同一来源与同一份配置。
 * 来源必须显式选择，缺少运行期或参数非法时直接启动失败，不做静默兜底。
 * <p>
 * 签名快照相关装配刻意下沉到 {@link SignedRuntimeBeans}：它整体挂在
 * {@code @ConditionalOnClass(name=...)} 下，因此**只用 properties 的宿主不需要引入 rule-nacos**。
 * 之前直接在方法参数里声明 {@code SignedPolicyRuntime}，会让纯 properties 应用启动即
 * {@code TypeNotPresentException}——demo 模块就是被这个问题挡住的。
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "resilio.spring", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(ResilioSpringProperties.class)
@Import(ResilioPolicySourceAutoConfiguration.SignedRuntimeBeans.class)
public class ResilioPolicySourceAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public GovernancePolicySource resilioGovernancePolicySource(
            ResilioSpringProperties properties,
            ObjectProvider<SignedSnapshotPolicySource> signedSources) {
        return switch (properties.getPolicySource()) {
            case PROPERTIES -> {
                var guards = properties.buildGuards();
                if (guards.isEmpty()) {
                    throw new IllegalStateException("policy-source=properties 需要至少一条 resilio.spring.policies 配置");
                }
                yield FixedPolicySource.of(guards);
            }
            case SIGNED_SNAPSHOT -> {
                var source = signedSources.getIfAvailable();
                if (source == null) {
                    throw new IllegalStateException("policy-source=signed-snapshot 需要 SignedPolicyRuntime Bean");
                }
                // 资源集合由当前签名快照决定，不再需要单一 resource-key。
                yield source;
            }
        };
    }

    /** 仅当 classpath 上存在 SignedPolicyRuntime（即引入 rule-nacos）时才装配。 */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime")
    static class SignedRuntimeBeans {

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnBean(com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime.class)
        public SignedSnapshotPolicySource resilioSignedSnapshotPolicySource(
                com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime runtime) {
            return new SignedSnapshotPolicySource(runtime);
        }
    }
}
