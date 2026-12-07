package com.yakim.middleware.resilio.gateway;

import com.yakim.middleware.resilio.adapter.AdmissionResults;
import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.adapter.RejectionCode;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.Lease;
import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaResponseMark;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.core.Outcome;
import com.yakim.middleware.resilio.webflux.SharedQuotaBinding;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

/**
 * 网关入站准入：资源键取自路由表里的 routeId，而不是原始 URL。
 * <p>
 * 只有显式列入 {@code routeResources} 的路由才受治理；未列入的路由原样放行，
 * 避免在网关上把全部流量默认拒绝。列入后若无有效策略则按 failOnMissingPolicy 处理。
 * <p>
 * 准入只有内存 CAS 与短临界区，无阻塞调用，可运行在 event loop 上；
 * 早于路由转发过滤器执行，业务不会被提前触发。
 * <p>
 * 主体级共享配额排在本地准入之后，并且与 WebFlux 适配器共用同一套主体与配额抽象。
 */
public final class GovernedGlobalFilter implements GlobalFilter, Ordered {
    private final GovernancePolicySource source;
    private final boolean failOnMissingPolicy;
    private final Map<String, String> routeResources;
    private final SharedQuotaBinding quota;

    public GovernedGlobalFilter(GovernancePolicySource source, boolean failOnMissingPolicy,
                                Map<String, String> routeResources) {
        this(source, failOnMissingPolicy, routeResources, null);
    }

    public GovernedGlobalFilter(GovernancePolicySource source, boolean failOnMissingPolicy,
                                Map<String, String> routeResources, SharedQuotaBinding quota) {
        this.source = source;
        this.failOnMissingPolicy = failOnMissingPolicy;
        this.routeResources = Map.copyOf(routeResources);
        this.quota = quota;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // 每次订阅单独取额；组装阶段不占用额度。
        return Mono.defer(() -> admit(exchange, chain));
    }

    private Mono<Void> admit(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route == null) return chain.filter(exchange);
        String resourceKey = routeResources.get(route.getId());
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
        return subjectAware(exchange, resourceKey, chain, lease);
    }

    private Mono<Void> subjectAware(ServerWebExchange exchange, String resourceKey, GatewayFilterChain chain,
                                    Lease lease) {
        if (quota == null) return proceed(exchange, chain, lease);
        SharedQuotaRule rule = quota.rules().ruleFor(resourceKey).orElse(null);
        if (rule == null) return proceed(exchange, chain, lease);
        return quota.subjects().resolve(exchange)
                .map(String::trim)
                .defaultIfEmpty("")
                .flatMap(subject -> subject.isEmpty()
                        ? missingSubject(exchange, chain, lease)
                        : quota.gate().decide(rule, subject)
                                .flatMap(decision -> decision.admitted()
                                        ? proceed(mark(exchange, decision), chain, lease)
                                        : rejectQuota(exchange, lease, decision)));
    }

    /** 降级放行时把策略名写进响应头：与 Servlet 侧同一头名同一取值规则。 */
    private ServerWebExchange mark(ServerWebExchange exchange, QuotaDecision decision) {
        if (decision instanceof QuotaDecision.Degraded degraded) {
            exchange.getResponse().getHeaders().set(QuotaResponseMark.HEADER,
                    QuotaResponseMark.policyOf(degraded.reason()));
        }
        return exchange;
    }

    private Mono<Void> missingSubject(ServerWebExchange exchange, GatewayFilterChain chain, Lease lease) {
        return quota.failOnMissingSubject()
                ? rejectQuota(exchange, lease, RejectionCode.SUBJECT_MISSING, 0)
                : proceed(exchange, chain, lease);
    }

    private Mono<Void> proceed(ServerWebExchange exchange, GatewayFilterChain chain, Lease lease) {
        return chain.filter(exchange).doFinally(signal -> lease.complete(outcome(exchange, signal)));
    }

    private Mono<Void> rejectQuota(ServerWebExchange exchange, Lease lease, QuotaDecision decision) {
        return decision instanceof QuotaDecision.Limited limited
                ? rejectQuota(exchange, lease, RejectionCode.RATE_LIMITED, limited.retryAfterNanos())
                : rejectQuota(exchange, lease, RejectionCode.SHARED_QUOTA_UNAVAILABLE, 0);
    }

    private Mono<Void> rejectQuota(ServerWebExchange exchange, Lease lease, RejectionCode code, long retryAfterNanos) {
        // 本地已经放行过：必须释放占用，且自己的拒绝不计入依赖失败。
        lease.complete(Outcome.CANCELLED);
        return reject(exchange, code, retryAfterNanos);
    }

    private static Outcome outcome(ServerWebExchange exchange, SignalType signal) {
        return switch (signal) {
            case ON_ERROR -> Outcome.FAILURE;
            case CANCEL -> Outcome.CANCELLED;
            default -> {
                var status = exchange.getResponse().getStatusCode();
                yield AdmissionResults.classify(status == null ? 200 : status.value(), null);
            }
        };
    }

    private static Mono<Void> reject(ServerWebExchange exchange, RejectionCode code, long retryAfterNanos) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.valueOf(code.httpStatus()));
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        long seconds = retryAfterNanos <= 0 ? 0 : (retryAfterNanos + 999_999_999L) / 1_000_000_000L;
        if (seconds > 0) response.getHeaders().set("Retry-After", Long.toString(seconds));
        StringBuilder body = new StringBuilder(64).append("{\"error\":\"").append(code.name()).append('"');
        if (seconds > 0) body.append(",\"retryAfterSeconds\":").append(seconds);
        body.append('}');
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body.toString().getBytes(StandardCharsets.UTF_8))));
    }

    /** 早于 RouteToRequestUrlFilter（10000）等转发类过滤器。 */
    @Override
    public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 100; }
}
