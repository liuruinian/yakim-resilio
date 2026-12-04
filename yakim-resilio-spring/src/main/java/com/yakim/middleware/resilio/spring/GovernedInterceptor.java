package com.yakim.middleware.resilio.spring;

import com.yakim.middleware.resilio.adapter.AdmissionResults;
import com.yakim.middleware.resilio.adapter.GovernancePolicySource;
import com.yakim.middleware.resilio.adapter.RejectionCode;
import com.yakim.middleware.resilio.core.Admission;
import com.yakim.middleware.resilio.core.Lease;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.Map;
import java.util.Optional;

import org.springframework.util.AntPathMatcher;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Servlet 入站准入。请求进入处理器前取额，处理器结束后按结果完成，业务至多执行一次。
 * <p>
 * 资源解析优先级：方法 {@link Governed} → 控制器类型 {@link Governed} → 路由模板映射。
 * 三者都未命中时不干预该请求，不对外宣称已受保护。
 * <p>
 * Servlet 异步：首次分派准入后把 Lease 挂在请求属性上；异步再分派时会再次进入 preHandle，
 * 此时直接复用，不重复取额，最终仍只完成一次。Lease 本身幂等，重复完成不会二次释放。
 * <p>
 * 本适配器不做跨请求重试，也不把拒绝或异常转换成业务侧可自动重放的信号。
 */
public final class GovernedInterceptor implements AsyncHandlerInterceptor {
    private static final String LEASE_ATTRIBUTE = GovernedInterceptor.class.getName() + ".lease";
    private final GovernancePolicySource source;
    private final boolean failOnMissingPolicy;
    private final Map<String, String> routeResources;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public GovernedInterceptor(GovernancePolicySource source, boolean failOnMissingPolicy,
                               Map<String, String> routeResources) {
        this.source = source;
        this.failOnMissingPolicy = failOnMissingPolicy;
        this.routeResources = Map.copyOf(routeResources);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (request.getAttribute(LEASE_ATTRIBUTE) != null) {
            // 异步再分派：本次不是新调用，复用首次准入。
            return true;
        }
        Resolution resolution = resolve(request, handler);
        if (resolution == null) return true;

        if (resolution.expectedPolicyId() != null) {
            Optional<String> actual = source.policyId(resolution.resourceKey());
            if (actual.isPresent() && !actual.get().equals(resolution.expectedPolicyId())) {
                throw new GovernedRejectionException(RejectionCode.POLICY_MISMATCH, 0);
            }
        }

        Optional<Admission> admission = source.acquire(resolution.resourceKey());
        if (admission.isEmpty()) {
            if (failOnMissingPolicy) {
                throw new GovernedRejectionException(RejectionCode.NO_POLICY, 0);
            }
            return true;
        }
        if (admission.get() instanceof Admission.Allowed allowed) {
            request.setAttribute(LEASE_ATTRIBUTE, allowed.lease());
            return true;
        }
        throw GovernedRejectionException.of((Admission.Rejected) admission.get());
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                Exception ex) {
        Object value = request.getAttribute(LEASE_ATTRIBUTE);
        if (!(value instanceof Lease lease)) return;
        request.removeAttribute(LEASE_ATTRIBUTE);
        lease.complete(AdmissionResults.classify(response.getStatus(), ex));
    }

    @Override
    public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                                               Object handler) {
        // 请求转异步：占用持续到真实终止，此处不释放。
    }

    private Resolution resolve(HttpServletRequest request, Object handler) {
        if (handler instanceof HandlerMethod method) {
            Governed declared = method.getMethodAnnotation(Governed.class);
            if (declared == null) declared = method.getBeanType().getAnnotation(Governed.class);
            if (declared != null) {
                if (declared.resource().isBlank()) throw new IllegalStateException("@Governed.resource 不能为空");
                return new Resolution(declared.resource(), declared.policyId().isBlank() ? null : declared.policyId());
            }
        }
        if (routeResources.isEmpty()) return null;
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!(pattern instanceof String template) || template.isEmpty()) return null;
        String direct = routeResources.get(template);
        if (direct != null) return new Resolution(direct, null);
        for (Map.Entry<String, String> entry : routeResources.entrySet()) {
            // 只与路由模板比较，绝不用原始 URI，避免把订单号等高基数路径登记成资源。
            if (matcher.match(entry.getKey(), template)) return new Resolution(entry.getValue(), null);
        }
        return null;
    }

    private record Resolution(String resourceKey, String expectedPolicyId) {
    }
}
