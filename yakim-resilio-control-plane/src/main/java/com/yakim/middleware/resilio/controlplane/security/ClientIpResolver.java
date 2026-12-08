package com.yakim.middleware.resilio.controlplane.security;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;

/**
 * 客户端地址解析：决定是否相信 {@code X-Forwarded-For}。
 * <p>
 * 这里不是「取第一段」那么简单——第一段完全由客户端写入，可信代理一般是**追加**而不是覆写。
 * 因此开启信任时按标准算法从右向左跳过可信代理，取第一个不可信跳点；全部可信时取最左。
 * 仍然要求：入口代理必须由运维保证可信，否则再正确的解析也挡不住伪造。
 * <p>
 * 开启信任却未列可信代理，构造时直接失败——这种配置等于把限速键交给调用方，
 * 与其带病启动，不如启动不起来。
 */
public final class ClientIpResolver {

    private final boolean trustForwardedFor;
    private final List<String> trustedProxies;

    public ClientIpResolver(boolean trustForwardedFor, List<String> trustedProxies) {
        if (trustForwardedFor && (trustedProxies == null || trustedProxies.isEmpty())) {
            throw new IllegalStateException(
                    "resilio.security.trust-forwarded-for=true 但未配置 resilio.security.trusted-proxies："
                            + "任意客户端都能伪造 X-Forwarded-For 绕过按 IP 的登录限速，拒绝启动");
        }
        this.trustForwardedFor = trustForwardedFor;
        this.trustedProxies = trustedProxies == null ? List.of() : List.copyOf(trustedProxies);
    }

    public boolean trustingForwardedFor() {
        return trustForwardedFor;
    }

    public String resolve(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (!trustForwardedFor) return remote;
        String header = request.getHeader("X-Forwarded-For");
        if (header == null || header.isBlank()) return remote;
        String[] hops = header.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].trim();
            if (hop.isEmpty()) continue;
            if (!trustedProxies.contains(hop)) return hop;
        }
        return hops[0].trim();
    }

    /** 供装配层使用：把逗号分隔的配置转成不可变列表，并去掉空项。 */
    public static List<String> parseProxies(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
    }
}
