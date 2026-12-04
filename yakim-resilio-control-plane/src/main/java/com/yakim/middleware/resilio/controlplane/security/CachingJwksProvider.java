package com.yakim.middleware.resilio.controlplane.security;

import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * 带 TTL 的 JWKS 缓存。
 * <p>
 * 刷新失败时保留上一次成功的公钥集合：令牌本身有 exp，保留旧键的风险有限；
 * 而瞬时网络抖动就让整条管理面全部 401，是更常见的生产事故。
 * 首次获取就失败时仍然抛错——没有可信公钥时不能放行。
 */
final class CachingJwksProvider implements Supplier<Jwks> {
    private final JwksSource source;
    private final Duration ttl;
    private final Supplier<Instant> clock;
    private volatile Jwks cached;
    private volatile Instant expiresAt = Instant.EPOCH;

    CachingJwksProvider(JwksSource source, Duration ttl, Supplier<Instant> clock) {
        this.source = source;
        this.ttl = ttl;
        this.clock = clock;
    }

    @Override
    public Jwks get() {
        Jwks current = cached;
        if (current != null && clock.get().isBefore(expiresAt)) return current;
        synchronized (this) {
            if (cached != null && clock.get().isBefore(expiresAt)) return cached;
            try {
                cached = Jwks.parse(source.fetch());
                expiresAt = clock.get().plus(ttl);
                return cached;
            } catch (RuntimeException failure) {
                if (cached != null) return cached;
                throw failure;
            }
        }
    }
}
