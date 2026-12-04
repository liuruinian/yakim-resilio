package com.yakim.middleware.resilio.webflux;

import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 响应式主体抽取交点。与 MVC 版本语义一致，只是不能返回 null：
 * 没有可识别主体时返回 {@link Mono#empty()}，由调用方按 fail-on-missing-subject 处理。
 * <p>
 * 绝不能用 ThreadLocal 实现：WebFlux 上一个线程会处理多个请求，ThreadLocal 会把 A 请求的主体
 * 传给 B 请求，这种错误在小流量下根本测不出来。
 */
@FunctionalInterface
public interface ReactiveSubjectResolver {
    Mono<String> resolve(ServerWebExchange exchange);
}
