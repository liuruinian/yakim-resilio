package com.yakim.middleware.resilio.spring;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

import org.springframework.core.Ordered;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.ModelAndView;

/**
 * 只处理治理拒绝，其余异常原样返回 null 交给宿主既有解析链，避免改变宿主错误契约。
 * 直接写出有界 JSON，不依赖宿主消息转换器，也不输出规则、资源键或堆栈。
 */
public final class GovernedExceptionResolver implements HandlerExceptionResolver, Ordered {
    private static final String JSON = "application/json";

    @Override
    public ModelAndView resolveException(HttpServletRequest request, HttpServletResponse response,
                                         Object handler, Exception ex) {
        if (!(ex instanceof GovernedRejectionException rejection)) return null;
        long seconds = rejection.retryAfterSeconds();
        if (seconds > 0) response.setHeader("Retry-After", Long.toString(seconds));
        response.setStatus(rejection.code().httpStatus());
        response.setCharacterEncoding("UTF-8");
        response.setContentType(JSON);
        StringBuilder body = new StringBuilder(64).append("{\"error\":\"").append(rejection.code().name()).append('"');
        if (seconds > 0) body.append(",\"retryAfterSeconds\":").append(seconds);
        body.append('}');
        try {
            response.getWriter().write(body.toString());
            response.flushBuffer();
        } catch (IOException clientGone) {
            // 客户端已断开，响应无法补写；仍视为已处理，避免其他解析器重复写同一响应。
        }
        return new ModelAndView();
    }

    /**
     * 先于宿主解析器注册，但仅拦截本适配器自身异常。
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
