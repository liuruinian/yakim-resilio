package com.yakim.middleware.resilio.controlplane.domain;

/**
 * 把权威配置投递到 Redis 的端口。
 * <p>
 * 单独抽出来（而不是让应用层直接依赖 Redis 客户端）有两个目的：
 * 应用层可以在没有 Redis 的情况下单测投影语义；实现可以选择阻塞客户端而不污染领域层。
 */
public interface SharedQuotaSink {
    /**
     * @param epoch         目标版本，Redis 只能接受比现存严格更大的值
     * @param expectedEpoch 当前认为已生效的版本，用于发现绕过控制面的改动
     */
    Result apply(SharedQuotaSpec spec, long epoch, long expectedEpoch);

    enum Result {
        /** 已按本次 epoch 写入。 */
        APPLIED,
        /** Redis 已有不小于目标版本的配置，属于幂等重放。 */
        STALE,
        /** 期望版本与 Redis 不一致：有人绕过控制面改过配置，需要人工确认。 */
        CONFLICT,
        /** Redis 不可用或配置语义异常，保持待投影状态等待重试。 */
        UNAVAILABLE
    }
}
