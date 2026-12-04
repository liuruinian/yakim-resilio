package com.yakim.middleware.resilio.example;

import com.alibaba.nacos.api.NacosFactory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.yakim.middleware.resilio.core.*;
import com.yakim.middleware.resilio.rule.nacos.*;
import com.yakim.middleware.resilio.rule.protocol.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * 仅供本地集群验收的编程式样例，不是面向公网的业务服务或 Spring 适配器。
 */
public final class LocalExample {
    private static final String DEMO_RESOURCE = "demo.request";

    public static void main(String[] args) throws Exception {
        if (!"local-integration".equals(required("RESILIO_PROFILE"))) throw new IllegalStateException("仅允许本地联调");
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "warn");
        String podUid = required("RESILIO_POD_UID");
        String bootId = UUID.randomUUID().toString();
        var scope = new RuleDocument.Scope("local", "integration", "demo-local");
        var runtime = new SignedPolicyRuntime(scope, Map.of("local-key-1", RuleCodec.publicKey(required("RESILIO_SIGNING_PUBLIC_KEY"))),
                Path.of("/var/lib/resilio/last-good.json"), Long.parseLong(System.getenv().getOrDefault("RESILIO_MIN_REVISION", "0")), NanoClock.system());
        runtime.restore(Path.of("/etc/resilio/bootstrap-policy.json"));
        var properties = new Properties();
        properties.setProperty("serverAddr", required("RESILIO_NACOS_SERVER"));
        properties.setProperty("namespace", "resilio-local-integration");
        properties.setProperty("username", "resilio-reader");
        properties.setProperty("password", required("RESILIO_NACOS_PASSWORD"));
        properties.setProperty("configRequestTimeout", "3000");
        var config = NacosFactory.createConfigService(properties);
        var client = new NacosPolicyClient(config, runtime, scope, podUid, bootId, required("RESILIO_APP_TOKEN"),
                URI.create(required("RESILIO_CONTROL_PLANE")));
        var pool = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), new ThreadPoolExecutor.CallerRunsPolicy());
        var server = HttpServer.create(new InetSocketAddress(8080), 32);
        server.setExecutor(pool);
        server.createContext("/health/live", exchange -> respond(exchange, 200, Map.of("live", true)));
        server.createContext("/health/ready", exchange -> respond(exchange, client.ready() ? 200 : 503, Map.of("ready", client.ready())));
        server.createContext("/demo/status", exchange -> respond(exchange, 200, Map.of("podUid", podUid, "bootId", bootId, "ready", client.ready(), "policy", runtime.view())));
        server.createContext("/demo/work", exchange -> {
            if (!exchange.getRequestMethod().equals("GET")) {
                respond(exchange, 405, Map.of("reason", "METHOD_NOT_ALLOWED"));
                return;
            }
            try {
                if (!client.ready()) {
                    respond(exchange, 503, Map.of("reason", "NO_VALID_RULE"));
                    return;
                }
                Admission admission = runtime.tryAcquire(DEMO_RESOURCE);
                if (admission instanceof Admission.Rejected rejected) {
                    respond(exchange, rejected.reason() == Admission.Reason.RATE_LIMITED ? 429 : 503,
                            Map.of("reason", rejected.reason(), "retryAfterNanos", rejected.retryAfterNanos()));
                    return;
                }
                try (Lease lease = ((Admission.Allowed) admission).lease()) {
                    String query = Objects.toString(exchange.getRequestURI().getQuery(), "");
                    if (query.equals("slow=true")) Thread.sleep(150);
                    boolean failed = query.equals("fail=true");
                    lease.complete(failed ? Outcome.FAILURE : Outcome.SUCCESS);
                    respond(exchange, failed ? 502 : 200, Map.of("result", failed ? "FAILURE" : "SUCCESS"));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                respond(exchange, 503, Map.of("reason", "INTERRUPTED"));
            } catch (IllegalStateException notReady) {
                respond(exchange, 503, Map.of("reason", "NO_VALID_RULE"));
            }
        });
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(2);
            client.close();
            pool.shutdown();
            try {
                config.shutDown();
            } catch (Exception ignored) {
            }
        }));
        server.start();
        client.start();
    }

    private static void respond(HttpExchange exchange, int status, Object body) throws java.io.IOException {
        byte[] bytes = RuleCodec.write(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        } finally {
            exchange.close();
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("缺少配置: " + name);
        return value;
    }
}
