package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.spring.GovernedExceptionResolver;
import com.yakim.middleware.resilio.spring.GovernedInterceptor;
import java.util.List;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 仅 Servlet MVC 装配；未开启时不注册拦截器或异常解析器。
 * 不启用 AOP，也不改动宿主的消息转换、拦截器顺序或错误契约。
 */
@AutoConfiguration(after = ResilioPolicySourceAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "resilio.spring", name = "enabled", havingValue = "true")
public class ResilioSpringAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public GovernedInterceptor resilioGovernedInterceptor(GovernancePolicySource source,
                                                          ResilioSpringProperties properties) {
        return new GovernedInterceptor(source, properties.isFailOnMissingPolicy(),
                properties.getMvc().getRouteResources());
    }

    @Bean
    @ConditionalOnMissingBean(name = "resilioGovernedWebMvcConfigurer")
    @ConditionalOnProperty(prefix = "resilio.spring.mvc", name = "enabled", havingValue = "true",
            matchIfMissing = true)
    public WebMvcConfigurer resilioGovernedWebMvcConfigurer(GovernedInterceptor interceptor) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(interceptor).order(GovernedInterceptor.ORDER);
            }

            @Override
            public void configureHandlerExceptionResolvers(List<HandlerExceptionResolver> resolvers) {
                // 置顶保证拒绝映射稳定，但不影响其他异常继续走宿主解析链。
                resolvers.add(0, new GovernedExceptionResolver());
            }
        };
    }
}
