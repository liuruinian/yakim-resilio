package com.yakim.middleware.resilio.controlplane.security;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** JWKS 文本来源。抽出来是为了让验签链路能用真实 HTTP 端点验证，也能在测试里换成固定文本。 */
@FunctionalInterface
public interface JwksSource {
    String fetch();
}

/** 通过 HTTP 取 JWKS 文本（不做缓存，缓存由 {@link CachingJwksProvider} 负责）。 */
final class HttpJwksSource implements JwksSource {
    private final URI uri;
    private final HttpClient client;

    HttpJwksSource(URI uri) {
        this.uri = uri;
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    }

    @Override
    public String fetch() {
        try {
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new IllegalStateException("JWKS 端点返回 " + response.statusCode());
            return response.body();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("JWKS 获取被中断", interrupted);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("JWKS 获取失败", failure);
        }
    }
}
