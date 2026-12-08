package com.yakim.middleware.resilio.example.mvc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * 用随机端口跑真实 Servlet 栈：断言的是“装配是否正确”，不是内核语义
 * （内核语义已有 96.7% 覆盖率的单测）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ExampleMvcGovernanceTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void burstIsConsumedThenRejectedWithRetryAfter() {
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/demo/token-1", String.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/demo/token-2", String.class).getStatusCode());

        ResponseEntity<String> rejected = rest.getForEntity("/api/demo/token-3", String.class);

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, rejected.getStatusCode());
        assertNotNull(rejected.getHeaders().getFirst("Retry-After"), "429 必须带 Retry-After");
        assertTrue(rejected.getBody() != null && rejected.getBody().contains("RATE_LIMITED"),
                "响应体只允许稳定原因码，实际: " + rejected.getBody());
    }

    @Test
    void routeTemplateMappingAppliesAndUnlistedPathIsUntouched() {
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/demo/mapped/42", String.class).getStatusCode());
        assertEquals(HttpStatus.OK, rest.getForEntity("/api/demo/public/ping", String.class).getStatusCode());
    }

    @Test
    void outboundFailureFallsBackInsteadOfThrowing() {
        ResponseEntity<String> first = rest.getForEntity("/api/demo/outbound?fail=true", String.class);
        ResponseEntity<String> second = rest.getForEntity("/api/demo/outbound?fail=true", String.class);

        assertEquals(HttpStatus.OK, first.getStatusCode());
        assertTrue(first.getBody() != null && first.getBody().contains("fallback"));
        assertTrue(second.getBody() != null && second.getBody().contains("fallback"));
    }
}
