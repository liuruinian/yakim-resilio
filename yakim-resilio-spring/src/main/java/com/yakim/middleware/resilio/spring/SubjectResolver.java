package com.yakim.middleware.resilio.spring;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 主体标识抽取交点。框架只规定「怎么用」，不规定「从哪里来」：
 * 请求头、JWT 声明、租户号、设备指纹都由使用方实现，并由部署方保证不可被客户端伪造。
 * <p>
 * 默认实现 {@link HeaderSubjectResolver} 读约定请求头，前提是网关已剥离并重写同名头。
 * 框架不做任何「取不到就用 IP 兜底」的推断——那会让总量控制悄悄退化成来源级限流。
 */
@FunctionalInterface
public interface SubjectResolver {
    /** @return 主体标识；null 或空白表示本请求没有可识别主体 */
    String resolve(HttpServletRequest request);
}
