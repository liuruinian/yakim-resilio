package com.yakim.middleware.resilio.controlplane.domain;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import java.util.Optional;
import java.util.UUID;

/** 共享配额配置的持久化端口。 */
public interface SharedQuotaStore {
    /** 原子写入并递增 epoch；返回本次生效的 epoch。绝不接受调用方指定版本。 */
    long publish(SharedQuotaSpec spec);

    /** 读取待投影行（{@code projected_epoch < epoch}），按 epoch 从旧到新排列。 */
    java.util.List<Pending> pending(int limit);

    /** 推进投影进度；只有 {@code projected_epoch} 仍然落后才会生效，返回是否真的推进了。 */
    boolean markProjected(UUID id, long epoch);

    /** 记录投影失败原因，不推进进度，下一轮会重试。 */
    void markReason(UUID id, String reason);

    Optional<Pending> find(SharedQuotaRef ref);

    /** 一行待投影配置：epoch 是目标版本，projectedEpoch 是 Redis 侧已知生效的版本。 */
    record Pending(UUID id, SharedQuotaSpec spec, long epoch, long projectedEpoch) { }
}
