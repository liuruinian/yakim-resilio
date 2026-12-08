package com.yakim.middleware.resilio.example.webflux;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * 响应式端点。
 * <p>
 * 此处没有 {@code @Governed}：WebFilter 阶段拿不到处理器注解，资源键只能来自路由模板配置
 * （见 application.yml 的 {@code resilio.spring.reactive.route-resources}）。
 */
@RestController
public class ReactiveDemoController {

    @GetMapping("/api/demo/{id}")
    public Mono<Map<String, Object>> demo(@PathVariable("id") String id) {
        return Mono.just(Map.of("endpoint", "reactive", "id", id));
    }

    /** 未列入 route-resources 的路径：不受治理，用来对照“没配就没拦”。 */
    @GetMapping("/public/ping")
    public Mono<String> ping() {
        return Mono.just("pong");
    }
}
