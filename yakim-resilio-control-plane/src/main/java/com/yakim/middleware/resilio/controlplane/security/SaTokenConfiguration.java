package com.yakim.middleware.resilio.controlplane.security;

import cn.dev33.satoken.interceptor.SaInterceptor;
import cn.dev33.satoken.stp.StpUtil;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 管理台会话拦截器：**只拦 `/console/api/**`**。
 * <p>
 * 刻意不覆盖 `/api/v1/**`：那是机器凭据（静态 token / OIDC）的地盘，SDK 与自动化脚本依赖它。
 * 两套凭据各走各的路径，审计上「这次调用以谁的身份通过」才有唯一答案。
 */
@Configuration
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class SaTokenConfiguration implements WebMvcConfigurer {

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // isAnnotation(true) 让 @SaCheckPermission 生效；登录前必须先放行登录端点。
        registry.addInterceptor(new SaInterceptor(handle -> StpUtil.checkLogin()).isAnnotation(true))
                .addPathPatterns("/console/api/**")
                .excludePathPatterns("/console/api/session/login");
    }
}
