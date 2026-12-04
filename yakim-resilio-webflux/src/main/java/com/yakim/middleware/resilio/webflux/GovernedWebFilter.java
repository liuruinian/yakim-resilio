package com.yakim.middleware.resilio.webflux;

import com.yakim.middleware.resilio.adapter.AdmissionResults;
import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.adapter.RejectionCode;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.Lease;
import com.yakim.middleware.resilio.core.Outcome;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * WebFlux 入站准入：在订阅时取额，每个订阅持有独立 Lease，完成/错误/取消都只终结一次。
 * <p>
 * 不使用 ThreadLocal 传递主体：本适配器不做身份维度，资源键只来自配置的路由模板。
 * 准入只做内存 CAS 与短临界区，不发起任何阻塞调用，因此可以直接运行在 event loop 上。
 * <p>
 * WebFilter 阶段拿不到 HandlerMethod，故只支持按路由模板匹配；需要 @Governed 请使用 MVC 适配器。
 */
public final class GovernedWebFilter implements WebFilter, Ordered {
    private static final PathPatternParser PARSER = PathPatternParser.defaultInstance;
    private final GovernancePolicySource source;
    private final boolean failOnMissingPolicy;
    private final Map<String, PathPattern> routes;

    public GovernedWebFilter(GovernancePolicySource source, boolean failOnMissingPolicy, Map<String, String> routeResources) {
        this.source = source;
        this.failOnMissingPolicy = failOnMissingPolicy;
        var patterns = new LinkedHashMap<String, PathPattern>();
        routeResources.forEach((pattern, resource) -> patterns.put(resource, PARSER.parse(pattern)));
        this.routes = Map.copyOf(patterns);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        // defer 保证“每次订阅”单独取额，而不是在组装时提前占用。
        return Mono.defer(() -> admit(exchange, chain));
    }

    private Mono<Void> admit(ServerWebExchange exchange, WebFilterChain chain) {
        String resourceKey = resolve(exchange.getRequest().getPath().pathWithinApplication());
        if (resourceKey == null) return chain.filter(exchange);

        Optional<Admission> admission;
        try {
            admission = source.acquire(resourceKey);
        } catch (RuntimeException failure) {
            return reject(exchange, RejectionCode.NO_POLICY, 0);
        }
        if (admission.isEmpty()) {
            return failOnMissingPolicy ? reject(exchange, RejectionCode.NO_POLICY, 0) : chain.filter(exchange);
        }
        if (admission.get() instanceof Admission.Rejected rejected) {
            return reject(exchange, RejectionCode.of(rejected.reason()), rejected.retryAfterNanos());
        }
        Lease lease = ((Admission.Allowed) admission.get()).lease();
        // 迟到回调与重复信号由 Lease 自身 CAS 去重，这里只在首个终止信号释放一次。
        return chain.filter(exchange).doFinally(signal -> lease.complete(outcome(exchange, signal)));
    }

    private String resolve(PathContainer path) {
        for (var entry : routes.entrySet()) {
            if (entry.getValue().matches(path)) return entry.getKey();
        }
        return null;
    }

    private static Outcome outcome(ServerWebExchange exchange, SignalType signal) {
        return switch (signal) {
            case ON_ERROR -> Outcome.FAILURE;
            // 客户端取消不等于业务已停止，这里只记 CANCELLED，不计依赖失败。
            case CANCEL -> Outcome.CANCELLED;
            default -> {
                var status = exchange.getResponse().getStatusCode();
                yield AdmissionResults.classify(status == null ? 200 : status.value(), null);
            }
        };
    }

    private static Mono<Void> reject(ServerWebExchange exchange, RejectionCode code, long retryAfterNanos) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.valueOf(code.httpStatus()));
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        long seconds = retryAfterNanos <= 0 ? 0 : (retryAfterNanos + 999_999_999L) / 1_000_000_000L;
        if (seconds > 0) response.getHeaders().set("Retry-After", Long.toString(seconds));
        StringBuilder body = new StringBuilder(64).append("{\"error\":\"").append(code.name()).append('"');
        if (seconds > 0) body.append(",\"retryAfterSeconds\":").append(seconds);
        body.append('}');
        var buffer = response.bufferFactory().wrap(body.toString().getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    /** 早于业务与路由过滤器执行，但允许追踪类过滤器保持最前。 */
    @Override
    public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 50; }
}
