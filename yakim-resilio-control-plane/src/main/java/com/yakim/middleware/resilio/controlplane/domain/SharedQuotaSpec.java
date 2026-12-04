package com.yakim.middleware.resilio.controlplane.domain;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.redis.SharedQuotaConfig;
import java.util.Objects;

/**
 * 待发布的共享配额参数。epoch 不在这里：它由存储层原子递增，
 * 调用方永远不能自己指定版本，否则旧快照就能覆盖新配置。
 * <p>
 * 参数校验直接复用 Redis 侧的 {@link SharedQuotaConfig}，保证「控制面允许发布的参数」
 * 与「脚本能安全计算的参数」是同一套（含 {@code (burst-1)*step <= 2^52} 的精度约束）。
 */
public record SharedQuotaSpec(SharedQuotaRef ref, long permits, long periodMicros, int burst, String tag) {
    public SharedQuotaSpec {
        Objects.requireNonNull(ref, "ref");
        new SharedQuotaConfig(0, permits, periodMicros, burst, tag);
    }

    public SharedQuotaConfig toConfig(long epoch) {
        return new SharedQuotaConfig(epoch, permits, periodMicros, burst, tag);
    }
}
