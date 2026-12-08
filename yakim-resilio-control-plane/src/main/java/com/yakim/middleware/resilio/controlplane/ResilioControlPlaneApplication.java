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
        if (action.equals("probe-cluster")) {
            // 集群内探针：不需要 Web，跑完即退出；探针 bean 由 RESILIO_PROBE_CLUSTER=true 激活。
            var probe = new SpringApplication(ResilioControlPlaneApplication.class);
            probe.setWebApplicationType(WebApplicationType.NONE);
            probe.run(args).close();
            return;
        }
        if (action.equals("probe-http")) {
            // HTTP 探针需要真实 Servlet 栈；ApplicationRunner 在服务监听后自打一次请求。
            new SpringApplication(ResilioControlPlaneApplication.class).run(args).close();
            return;
        }
        if (!action.equals("serve") && !action.equals("bootstrap")) throw new IllegalArgumentException("未知启动模式");
        var application = new SpringApplication(ResilioControlPlaneApplication.class);
        if (action.equals("bootstrap")) application.setWebApplicationType(WebApplicationType.NONE);
        var context = application.run(args);
        if (action.equals("bootstrap")) context.close();
    }
}
