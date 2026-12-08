package com.yakim.middleware.resilio.example.webflux;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * 随机端口跑真实响应式栈：验证路由模板映射与拒绝语义确实生效。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
// 同上：显式固定 profile，不随父 shell 的环境变量变化。
@ActiveProfiles("default")
class ExampleWebfluxGovernanceTest {

    @Autowired
    private WebTestClient client;

    @Test
    void burstIsConsumedThenRejected() {
        client.get().uri("/api/demo/a").exchange().expectStatus().isOk();
        client.get().uri("/api/demo/b").exchange().expectStatus().isOk();

        client.get().uri("/api/demo/c").exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().exists("Retry-After")
                .expectBody(String.class).value(body -> {
                    if (body == null || !body.contains("RATE_LIMITED")) {
                        throw new AssertionError("响应体应只含稳定原因码，实际: " + body);
                    }
                });
    }

    @Test
    void unlistedPathIsUntouched() {
        client.get().uri("/public/ping").exchange().expectStatus().isOk();
    }
}
