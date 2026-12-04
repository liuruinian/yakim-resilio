package com.yakim.middleware.resilio.webflux;

import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 读约定请求头的主体解析。请求头可被客户端伪造，只有网关已剥离并重写该头时才可用。
 */
public final class HeaderReactiveSubjectResolver implements ReactiveSubjectResolver {
    private final String headerName;

    public HeaderReactiveSubjectResolver(String headerName) {
        if (headerName == null || headerName.isBlank()) {
            throw new IllegalArgumentException("subject 请求头名称不能为空");
        }
        this.headerName = headerName;
    }

    @Override
    public Mono<String> resolve(ServerWebExchange exchange) {
        return Mono.justOrEmpty(exchange.getRequest().getHeaders().getFirst(headerName));
    }

    public String headerName() {
        return headerName;
    }
}
