package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.security.ClientIpResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * 客户端地址解析装配。
 * <p>
 * 构造期即校验配置合法性（开启信任必须有可信代理列表）：配置错误让上下文启动失败，
 * 而不是带着「限速键可被伪造」的状态跑起来——这类问题不会在健康检查里暴露。
 */
@Configuration(proxyBeanMethods = false)
@Profile("local-integration")
public class ClientIpConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(ClientIpConfiguration.class);

    @Bean
    public ClientIpResolver clientIpResolver(
            @Value("${resilio.security.trust-forwarded-for:false}") boolean trustForwardedFor,
            @Value("${resilio.security.trusted-proxies:}") String trustedProxies) {
        ClientIpResolver resolver = new ClientIpResolver(
                trustForwardedFor, ClientIpResolver.parseProxies(trustedProxies));
        if (resolver.trustingForwardedFor()) {
            LOG.info("X-Forwarded-For 信任已开启，可信代理={}；入口代理必须覆写该头，否则仍可被伪造",
                    ClientIpResolver.parseProxies(trustedProxies));
        } else {
            LOG.info("X-Forwarded-For 信任关闭：登录限速按 remoteAddr 计数");
        }
        return resolver;
    }
}
