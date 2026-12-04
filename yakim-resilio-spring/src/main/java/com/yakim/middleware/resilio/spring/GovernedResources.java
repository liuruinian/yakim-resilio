package com.yakim.middleware.resilio.spring;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Optional;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

/**
 * 资源键解析：方法 {@link Governed} → 控制器类型 {@link Governed} → 路由模板映射。
 * <p>
 * 抽出来共用，避免本地准入与共享配额两道闸各写一份——解析规则一旦分叉，
 * 两道闸就会保护到不同的资源，而且这种偏差不会有测试报错。
 * 只与路由模板比较，绝不用原始 URI，避免把订单号等高基数路径登记成资源。
 */
public final class GovernedResources {
    private final Map<String, String> routeResources;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public GovernedResources(Map<String, String> routeResources) {
        this.routeResources = Map.copyOf(routeResources);
    }

    public Optional<Match> resolve(HttpServletRequest request, Object handler) {
        if (handler instanceof HandlerMethod method) {
            Governed declared = method.getMethodAnnotation(Governed.class);
            if (declared == null) declared = method.getBeanType().getAnnotation(Governed.class);
            if (declared != null) {
                if (declared.resource().isBlank()) {
                    throw new IllegalStateException("@Governed.resource 不能为空");
                }
                return Optional.of(new Match(declared.resource(),
                        declared.policyId().isBlank() ? null : declared.policyId()));
            }
        }
        if (routeResources.isEmpty()) return Optional.empty();
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!(pattern instanceof String template) || template.isEmpty()) return Optional.empty();
        String direct = routeResources.get(template);
        if (direct != null) return Optional.of(new Match(direct, null));
        for (Map.Entry<String, String> entry : routeResources.entrySet()) {
            if (matcher.match(entry.getKey(), template)) return Optional.of(new Match(entry.getValue(), null));
        }
        return Optional.empty();
    }

    /** expectedPolicyId 仅来自注解，用于发现「发布版本与代码声明不一致」。 */
    public record Match(String resourceKey, String expectedPolicyId) { }
}
