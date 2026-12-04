package com.yakim.middleware.resilio.spring;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明受治理资源；只写资源名和期望策略 ID，规则本体不进入代码。
 * 仅对 Spring MVC 处理方法或控制器类型生效，通过 HandlerMethod 读取，不使用 AOP，
 * 因此不受自调用、private/final 方法与代理失效限制。非 MVC 代码请直接使用 LocalGuard。
 * 显式声明的资源若无有效策略，默认拒绝请求，不静默放行。
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
public @interface Governed {
    /**
     * 低基数、稳定资源名，必须与策略快照中的 resourceKey 一致；禁止使用订单号、userId 等请求值。
     */
    String resource();

    /**
     * 期望的 policyId；非空时与策略来源提供的 ID 不一致即拒绝，用于发现配置漂移。
     */
    String policyId() default "";
}
