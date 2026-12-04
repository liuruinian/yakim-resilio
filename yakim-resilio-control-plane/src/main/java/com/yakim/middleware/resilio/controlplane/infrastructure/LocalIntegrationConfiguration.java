package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import com.yakim.middleware.resilio.rule.protocol.*;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import com.yakim.middleware.resilio.controlplane.domain.LocalIntegration;

import static com.yakim.middleware.resilio.controlplane.domain.LocalIntegration.KEY_ID;

import java.util.Map;
import java.util.Properties;

/**
 * 临时联调配置只能显式启用；秘密缺失立即启动失败，不提供默认口令。
 */
@Configuration
@Profile("local-integration")
@EnableScheduling
public class LocalIntegrationConfiguration {
    public static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少配置: " + name);
        return value;
    }

    @Bean
    public LocalIntegration localSettings() {
        return new LocalIntegration(required("RESILIO_ADMIN_TOKEN"), required("RESILIO_APP_TOKEN"),
                required("RESILIO_NACOS_SERVER"), required("RESILIO_NACOS_USERNAME"), required("RESILIO_NACOS_PASSWORD"),
                RuleCodec.privateKey(required("RESILIO_SIGNING_PRIVATE_KEY")),
                Map.of(KEY_ID, RuleCodec.publicKey(required("RESILIO_SIGNING_PUBLIC_KEY"))),
                System.getenv().getOrDefault("RESILIO_ACTION", "serve"));
    }

    @Bean(destroyMethod = "shutDown")
    public ConfigService nacosConfigService(LocalIntegration settings) throws Exception {
        var properties = new Properties();
        properties.setProperty("serverAddr", settings.nacosServer());
        properties.setProperty("namespace", "resilio-local-integration");
        properties.setProperty("username", settings.nacosUsername());
        properties.setProperty("password", settings.nacosPassword());
        properties.setProperty("configRequestTimeout", "3000");
        return NacosFactory.createConfigService(properties);
    }

    @Bean
    public ThreadPoolTaskScheduler taskScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("resilio-outbox-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }
}
