package com.yakim.middleware.resilio.example.mvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;

/**
 * 用随机端口跑真实 Servlet 栈：断言的是“装配是否正确”，不是内核语义
 * （内核语义已有 96.7% 覆盖率的单测）。
 * <p>
 * 刻意不用 {@code TestRestTemplate}：它在 classpath 有 HttpClient5 时会带上默认重试策略，
 * 遇到 429 会**按 Retry-After 睡眠后重试**，等令牌回补再返回 200——测试会变成
 * “等一小时”，或误判成限流没生效（这正是本次排查踩到的坑）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // 内联属性优先级高于 OS 环境变量：父 shell 残留的 SPRING_PROFILES_ACTIVE 不能影响测试。
        properties = "spring.profiles.active=default")
@ActiveProfiles("default")
class ExampleMvcGovernanceTest {

    @LocalServerPort
    private int port;

    /** 无重试、无连接复用、不把 4xx 当异常的最朴素客户端。 */
    private final RestTemplate rest = new RestTemplate(new SimpleClientHttpRequestFactory());

    {
        // 默认错误处理器会把 429 转成异常，断言就看不清状态码了。
        rest.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            public boolean hasError(ClientHttpResponse response) {
                return false;
            }
        });
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    @Test
    void burstIsConsumedThenRejectedWithRetryAfter() {
        // 专用资源 demo.strict：burst=1、补令牌 1h，断言不可能被墙钟抖动影响。
        assertEquals(HttpStatus.OK, rest.getForEntity(url("/api/demo/strict"), String.class).getStatusCode());

        ResponseEntity<String> rejected = rest.getForEntity(url("/api/demo/strict"), String.class);

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, rejected.getStatusCode());
        assertNotNull(rejected.getHeaders().getFirst("Retry-After"), "429 必须带 Retry-After");
        assertTrue(rejected.getBody() != null && rejected.getBody().contains("RATE_LIMITED"),
                "响应体只允许稳定原因码，实际: " + rejected.getBody());
    }

    @Test
    void routeTemplateMappingAppliesAndUnlistedPathIsUntouched() {
        assertEquals(HttpStatus.OK, rest.getForEntity(url("/api/demo/mapped/42"), String.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity(url("/api/demo/public/ping"), String.class).getStatusCode());
    }

    @Test
    void outboundFailureFallsBackInsteadOfThrowing() {
        ResponseEntity<String> first = rest.getForEntity(url("/api/demo/outbound?fail=true"), String.class);
        ResponseEntity<String> second = rest.getForEntity(url("/api/demo/outbound?fail=true"), String.class);

        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertTrue(first.getBody() != null && first.getBody().contains("fallback"));
        assertTrue(second.getBody() != null && second.getBody().contains("fallback"));
    }
}
