package com.yakim.middleware.resilio.redis;

/**
 * 权威侧无法给出「放行 / 不足」结论：配置缺失、算法标签不符（需迁移）或结果不可解析。
 * 基础设施故障应让 Redis 客户端异常原样抛出，两者在故障策略里分别对待。
 */
public class SharedQuotaUnavailableException extends RuntimeException {
    public SharedQuotaUnavailableException(String message) {
        super(message);
    }

    public SharedQuotaUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
