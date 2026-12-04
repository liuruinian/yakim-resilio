package com.yakim.middleware.resilio.rule.nacos;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 显式 local-integration profile 才运行；缺少真实环境时失败，不使用跳过或替身。
 */
class NacosMiddlewareIT {
    private static void awaitSubscribed(String dataId, String md5) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var uri = URI.create("http://" + required("RESILIO_IT_NACOS_SERVER")
                + "/nacos/v3/admin/cs/config/listener?namespaceId=resilio-local-integration&groupName=RESILIO&dataId=" + dataId);
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3))
                .header("accessToken", required("RESILIO_IT_NACOS_ADMIN_TOKEN")).GET().build();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        String diagnostic = "未取得响应";
        do {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            diagnostic = "HTTP " + response.statusCode() + ", "
                    + (response.body().contains("listenersStatus") ? response.body() : "无监听状态字段");
            if (response.statusCode() == 200 && response.body().contains(md5)) return;
            Thread.sleep(200);
        } while (System.nanoTime() - deadline < 0);
        fail("真实服务端未确认订阅注册: " + diagnostic);
    }

    private static void awaitConfig(ConfigService service, String dataId, String group, String expected) throws Exception {
        // Nacos 发布写入成功与异步 dump 可读取之间允许短暂延迟，不重发写操作。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        do {
            if (expected.equals(service.getConfig(dataId, group, 2_000))) return;
            Thread.sleep(100);
        } while (System.nanoTime() - deadline < 0);
        fail("发布内容在截止时间内仍不可读取");
    }

    private static ConfigService connect(String role) throws Exception {
        var props = new Properties();
        props.setProperty("serverAddr", required("RESILIO_IT_NACOS_SERVER"));
        props.setProperty("namespace", "resilio-local-integration");
        props.setProperty("username", role.equals("admin") ? "nacos" : "resilio-" + role);
        props.setProperty("password", required("RESILIO_IT_NACOS_" + role.toUpperCase(java.util.Locale.ROOT) + "_PASSWORD"));
        props.setProperty("enableRemoteSyncConfig", "true");
        return NacosFactory.createConfigService(props);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("真实中间件测试缺少配置: " + name);
        return value;
    }

    @ParameterizedTest
    @ValueSource(strings = {"reader", "admin"})
    void authenticatedReadOnlySubscriptionAndCompareAndSet(String subscriberRole) throws Exception {
        ConfigService writer = connect("publisher");
        ConfigService reader = connect(subscriberRole);
        String dataId = "middleware-gate-" + UUID.randomUUID() + ".json";
        String group = "RESILIO";
        String before = "{\"revision\":1}";
        String after = "{\"revision\":2}";
        var changed = new CountDownLatch(1);
        Listener listener = new Listener() {
            @Override
            public Executor getExecutor() {
                return null;
            }

            @Override
            public void receiveConfigInfo(String content) {
                if (after.equals(content)) changed.countDown();
            }
        };
        try {
            assertTrue(writer.publishConfig(dataId, group, before, "json"));
            awaitConfig(reader, dataId, group, before);
            assertEquals(before, reader.getConfigAndSignListener(dataId, group, 5_000, listener));
            String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(before.getBytes(StandardCharsets.UTF_8)));
            awaitSubscribed(dataId, md5);
            if (subscriberRole.equals("reader")) {
                try {
                    assertFalse(reader.publishConfig(dataId, group, "{\"unauthorized\":true}"), "只读账号不得发布配置");
                } catch (NacosException denied) {
                    assertEquals(403, denied.getErrCode());
                }
            }
            assertEquals(before, writer.getConfig(dataId, group, 5_000));
            assertFalse(writer.publishConfigCas(dataId, group, after, "0".repeat(32), "json"));
            assertEquals(before, writer.getConfig(dataId, group, 5_000));
            assertTrue(writer.publishConfigCas(dataId, group, after, md5, "json"));
            awaitConfig(reader, dataId, group, after);
            assertTrue(changed.await(30, TimeUnit.SECONDS), "真实 gRPC 订阅未收到变更");
            assertEquals(after, reader.getConfig(dataId, group, 5_000));
            assertFalse(writer.publishConfigCas(dataId, group, before, md5, "json"));
            assertEquals(after, writer.getConfig(dataId, group, 5_000));
        } finally {
            reader.removeListener(dataId, group, listener);
            reader.shutDown();
            writer.shutDown();
        }
    }
}
