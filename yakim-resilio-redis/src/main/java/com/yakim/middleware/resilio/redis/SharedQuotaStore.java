package com.yakim.middleware.resilio.redis;

/**
 * 同步访问 Redis 共享配额。实现可以选择阻塞式客户端；响应式路径必须另用响应式实现，
 * 不允许在 event loop 内调用本接口。
 */
public interface SharedQuotaStore {
    /** 返回脚本原始结果 {@code {code, value}}；基础设施故障必须抛出。 */
    long[] evaluate(String configKey, String stateKey);

    /** 返回脚本原始结果：1 写入成功，-1 过期写入，-2 期望 epoch 不匹配。 */
    long project(String configKey, long expectedEpoch, SharedQuotaConfig next);
}
