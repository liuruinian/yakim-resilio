package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.alibaba.nacos.api.config.ConfigService;
import com.yakim.middleware.resilio.controlplane.domain.*;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import static com.yakim.middleware.resilio.controlplane.domain.LocalIntegration.DATA_ID;

/**
 * 读取使用真实 HTTP API，避免 ConfigService 的离线 snapshot 回退污染 CAS 前置判定。
 */
@Component
@Profile("local-integration")
public class NacosReleaseTransport implements ReleaseTransport {
    private final ConfigService client;
    private final LocalIntegration settings;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public NacosReleaseTransport(ConfigService client, LocalIntegration settings) {
        this.client = client;
        this.settings = settings;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    @Override
    public String read() throws Exception {
        String form = "username=" + encode(settings.nacosUsername()) + "&password=" + encode(settings.nacosPassword());
        var login = HttpRequest.newBuilder(URI.create("http://" + settings.nacosServer() + "/nacos/v3/auth/user/login"))
                .timeout(Duration.ofSeconds(3)).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        Map<?, ?> authenticated = response(login, false);
        String token = (String) authenticated.get("accessToken");
        if (token == null) throw new IllegalStateException("NACOS_AUTH_FAILED");
        var request = HttpRequest.newBuilder(URI.create("http://" + settings.nacosServer()
                        + "/nacos/v3/admin/cs/config?namespaceId=resilio-local-integration&groupName=RESILIO&dataId=" + DATA_ID))
                .timeout(Duration.ofSeconds(3)).header("accessToken", token).GET().build();
        Map<?, ?> response = response(request, true);
        if (response == null) return null;
        if (!Integer.valueOf(0).equals(response.get("code"))) {
            if (Integer.valueOf(30004).equals(response.get("code"))) return null;
            throw new IllegalStateException("NACOS_READ_FAILED");
        }
        Object data = response.get("data");
        if (!(data instanceof Map<?, ?> config) || !(config.get("content") instanceof String content)) {
            throw new IllegalStateException("NACOS_INVALID_RESPONSE");
        }
        return content;
    }

    private Map<?, ?> response(HttpRequest request, boolean allowMissing) throws Exception {
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            if (allowMissing && response.statusCode() == 404) return null;
            if (response.statusCode() != 200) throw new IllegalStateException("NACOS_HTTP_" + response.statusCode());
            return RuleCodec.read(RuleCodec.utf8(body.readNBytes(RuleCodec.MAX_BYTES + 1)), Map.class);
        }
    }

    @Override
    public boolean compareAndSet(String content, String md5) throws Exception {
        if (md5 == null || !md5.matches("[0-9a-f]{32}")) throw new IllegalArgumentException("CAS 要求非空原文 MD5");
        return client.publishConfigCas(DATA_ID, "RESILIO", content, md5, "json");
    }

    @Override
    public boolean createSeed(String content) throws Exception {
        if (!settings.action().equals("bootstrap")) throw new IllegalStateException("仅初始化 Job 可以创建 seed");
        return client.publishConfig(DATA_ID, "RESILIO", content, "json");
    }
}
