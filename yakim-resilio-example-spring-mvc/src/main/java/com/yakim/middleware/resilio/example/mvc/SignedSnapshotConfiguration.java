package com.yakim.middleware.resilio.example.mvc;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.rule.nacos.NacosPolicyClient;
import com.yakim.middleware.resilio.rule.nacos.SignedPolicyRuntime;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import com.yakim.middleware.resilio.rule.protocol.RuleDocument;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * `signed` profile 的完整装配：{@link SignedPolicyRuntime}（验签 + last-good）+
 * {@link NacosPolicyClient}（订阅 DataId、周期轮询、注册/心跳/ACK）。
 * <p>
 * 与编程式样例 {@code example-local} 的接线一一对应，区别只是改成 Spring Bean：
 * <ul>
 *   <li>DataId 由客户端按 {@code resilio-<application>-policy.json} 生成，不需要配置；</li>
 *   <li>Nacos 地址/账号/验签公钥来自环境变量，不写进 YAML；</li>
 *   <li>缺少必需变量时**启动失败并列出缺哪些**，不静默回落到 properties。</li>
 * </ul>
 * 注意：快照应用前 {@code runtime.view().ready()} 为 false，显式声明的资源会按
 * {@code fail-on-missing-policy} 返回 503 NO_POLICY —— 这是「未就绪」而不是「配置错误」。
 */
@Configuration(proxyBeanMethods = false)
@Profile("signed")
public class SignedSnapshotConfiguration {

    @Bean
    public SignedPolicyRuntime signedPolicyRuntime() throws Exception {
        SignedPolicyRuntime runtime = new SignedPolicyRuntime(
                scope(),
                Map.of(env("RESILIO_PUBLIC_KEY_ID", "local-key-1"),
                        RuleCodec.publicKey(required("RESILIO_SIGNING_PUBLIC_KEY"))),
                Path.of(env("RESILIO_LAST_GOOD_CACHE", "/tmp/resilio-last-good.json")),
                Long.parseLong(env("RESILIO_MIN_REVISION", "0")),
                NanoClock.system());
        // 可选：首次启动没有 last-good 时用初始 seed 兜底；已验签的缓存优先。
        String seed = System.getenv("RESILIO_BOOTSTRAP_POLICY");
        if (seed != null && !seed.isBlank() && Files.exists(Path.of(seed))) {
            runtime.restore(Path.of(seed));
        }
        return runtime;
    }

    @Bean(destroyMethod = "close")
    public NacosPolicyClient nacosPolicyClient(SignedPolicyRuntime runtime) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("serverAddr", required("RESILIO_NACOS_SERVER"));
        properties.setProperty("namespace", env("RESILIO_NACOS_NAMESPACE", "resilio-local-integration"));
        // SDK 侧只读账号：与发布账号分离，写配置会被 Nacos 拒绝。
        properties.setProperty("username", env("RESILIO_NACOS_USERNAME", "resilio-reader"));
        properties.setProperty("password", required("RESILIO_NACOS_PASSWORD"));
        properties.setProperty("configRequestTimeout", "3000");
        ConfigService config = NacosFactory.createConfigService(properties);

        NacosPolicyClient client = new NacosPolicyClient(
                config, runtime, scope(),
                env("RESILIO_POD_UID", UUID.randomUUID().toString()),
                UUID.randomUUID().toString(),
                required("RESILIO_APP_TOKEN"),
                URI.create(required("RESILIO_CONTROL_PLANE")));
        client.start();
        return client;
    }

    private static RuleDocument.Scope scope() {
        return new RuleDocument.Scope(
                env("RESILIO_SCOPE_WORKSPACE", "local"),
                env("RESILIO_SCOPE_ENVIRONMENT", "integration"),
                env("RESILIO_SCOPE_APPLICATION", "demo-local"));
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "signed profile 缺少环境变量 " + name
                            + "；必需项：RESILIO_NACOS_SERVER、RESILIO_NACOS_PASSWORD、RESILIO_SIGNING_PUBLIC_KEY、"
                            + "RESILIO_APP_TOKEN、RESILIO_CONTROL_PLANE");
        }
        return value;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
