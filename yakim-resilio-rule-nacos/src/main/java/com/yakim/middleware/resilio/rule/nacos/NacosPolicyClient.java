package com.yakim.middleware.resilio.rule.nacos;

import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.yakim.middleware.resilio.rule.protocol.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 后台真实订阅/校验/ACK；单定时任务与单元素最新通知槽，不在业务路径通信。
 */
public final class NacosPolicyClient implements AutoCloseable {
    private final ConfigService config;
    private final SignedPolicyRuntime runtime;
    private final RuleDocument.Scope scope;
    private final String podUid;
    private final String bootId;
    private final String appToken;
    private final URI controlPlane;
    private final String dataId;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        var thread = new Thread(r, "resilio-policy-client");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicReference<String> notification = new AtomicReference<>();
    private final Listener listener;
    private String session;
    private volatile boolean registeredOnce;
    private boolean listening;
    private long nextFetch = System.nanoTime();
    private long nextHeartbeat = nextFetch;
    private SignedPolicyRuntime.Result pendingRejected;
    private volatile boolean closed;

    public NacosPolicyClient(ConfigService config, SignedPolicyRuntime runtime, RuleDocument.Scope scope,
                             String podUid, String bootId, String appToken, URI controlPlane) {
        this.config = Objects.requireNonNull(config);
        this.runtime = Objects.requireNonNull(runtime);
        this.scope = Objects.requireNonNull(scope);
        new SdkMessages.Register(scope, podUid, bootId, List.of(RuleCodec.CAPABILITY));
        this.podUid = podUid;
        this.bootId = bootId;
        this.appToken = Objects.requireNonNull(appToken);
        this.controlPlane = Objects.requireNonNull(controlPlane);
        this.dataId = "resilio-" + scope.application() + "-policy.json";
        this.listener = new Listener() {
            @Override
            public Executor getExecutor() {
                return null;
            }

            @Override
            public void receiveConfigInfo(String content) {
                if (content != null && content.length() <= RuleCodec.MAX_BYTES) notification.set(content);
                // 超大/空通知不装载；周期重新拉取可恢复最终状态，不积累无界队列。
            }
        };
    }

    public void start() {
        worker.scheduleWithFixedDelay(this::tick, 0, 1, TimeUnit.SECONDS);
    }

    /**
     * 首次只持有 seed 时等待期望版本确认；已验签的缓存支持离线重启。
     */
    public boolean ready() {
        return runtime.view().ready() && (registeredOnce || runtime.restoredFromCache());
    }

    private void tick() {
        if (closed) return;
        try {
            if (!listening) {
                String initial = config.getConfigAndSignListener(dataId, "RESILIO", 3_000, listener);
                listening = true;
                if (initial != null) notification.set(initial);
            }
            String latest = notification.getAndSet(null);
            long now = System.nanoTime();
            if (now - nextFetch >= 0) {
                nextFetch = now + TimeUnit.SECONDS.toNanos(5);
                String fetched = config.getConfig(dataId, "RESILIO", 3_000);
                if (fetched != null) latest = fetched;
            }
            if (latest != null) {
                var result = runtime.apply(latest);
                if (result != null && !result.result().equals("APPLIED")) pendingRejected = result;
            }
        } catch (Exception unavailable) {
            // Last Good 继续保护；下个周期补取，不在异常分支重复执行业务。
        }
        try {
            if (session == null) {
                String response = post("/sdk/v1/register", appToken,
                        new SdkMessages.Register(scope, podUid, bootId, List.of(RuleCodec.CAPABILITY)));
                var registration = RuleCodec.read(response, SdkMessages.Registration.class);
                session = registration.sessionToken();
                if (!registeredOnce) runtime.requireRevision(registration.requiredRevision());
                registeredOnce = true;
            }
            if (pendingRejected != null) {
                acknowledge(pendingRejected);
                pendingRejected = null;
            }
            var applied = runtime.retryApplied();
            if (applied != null) acknowledge(applied);
            long now = System.nanoTime();
            if (now - nextHeartbeat >= 0) {
                var view = runtime.view();
                post("/sdk/v1/heartbeat", session, new SdkMessages.Heartbeat(scope, podUid, bootId,
                        view.revision(), view.checksum(), view.ready()));
                nextHeartbeat = now + TimeUnit.SECONDS.toNanos(15);
            }
        } catch (Unauthorized expired) {
            session = null;
        } catch (Exception unavailable) {
            // ACK/心跳失败不会撤销已应用规则；下一周期幂等重报。
        }
    }

    private void acknowledge(SignedPolicyRuntime.Result result) throws IOException, InterruptedException {
        post("/sdk/v1/ack", session, new SdkMessages.Ack(scope, podUid, bootId, result.revision(), result.checksum(),
                result.result(), result.reason(), result.localRevision()));
    }

    private String post(String path, String token, Object value) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(controlPlane.resolve(path)).timeout(Duration.ofSeconds(3))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(RuleCodec.write(value))).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (response.statusCode() == 401) throw new Unauthorized();
            // 无法关联的篡改 ACK 返回 409；丢弃这一错误 ACK，但继续上报真实已应用版本。
            if (path.endsWith("/ack") && response.statusCode() == 409) return "{}";
            if (response.statusCode() / 100 != 2) throw new IOException("控制面暂不可用");
            return RuleCodec.utf8(body.readNBytes(RuleCodec.MAX_BYTES + 1));
        }
    }

    @Override
    public void close() {
        closed = true;
        worker.shutdownNow();
        config.removeListener(dataId, "RESILIO", listener);
        // ConfigService 的生命周期归宿主所有。
    }

    private static final class Unauthorized extends IOException {
    }
}
