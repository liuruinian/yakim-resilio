package com.yakim.middleware.resilio.spring;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;

/**
 * 读约定请求头的主体解析。
 * <p>
 * 请求头可被客户端伪造，因此只有网关剥离并重写该头时才可用；
 * 需要更强的身份保证时应改用 JWT 声明或服务端会话派生的 {@link SubjectResolver}。
 */
public final class HeaderSubjectResolver implements SubjectResolver {
    private final String headerName;

    public HeaderSubjectResolver(String headerName) {
        if (headerName == null || headerName.isBlank()) {
            throw new IllegalArgumentException("subject 请求头名称不能为空");
        }
        this.headerName = headerName;
    }

    @Override
    public String resolve(HttpServletRequest request) {
        Objects.requireNonNull(request, "request");
        return request.getHeader(headerName);
    }

    public String headerName() {
        return headerName;
    }
}
