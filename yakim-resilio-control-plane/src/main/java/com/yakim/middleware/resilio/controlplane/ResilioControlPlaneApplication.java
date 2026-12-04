package com.yakim.middleware.resilio.controlplane;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import com.yakim.middleware.resilio.controlplane.infrastructure.MigrationJob;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 控制面及独立 Job 入口；临时治理 API 仅在 local-integration profile 注册。
 */
@SpringBootApplication
public class ResilioControlPlaneApplication {
    public static void main(String[] args) throws Exception {
        String action = System.getenv().getOrDefault("RESILIO_ACTION", "serve");
        if (action.equals("migrate")) {
            MigrationJob.run();
            return;
        }
        if (!action.equals("serve") && !action.equals("bootstrap")) throw new IllegalArgumentException("未知启动模式");
        var application = new SpringApplication(ResilioControlPlaneApplication.class);
        if (action.equals("bootstrap")) application.setWebApplicationType(WebApplicationType.NONE);
        var context = application.run(args);
        if (action.equals("bootstrap")) context.close();
    }
}
