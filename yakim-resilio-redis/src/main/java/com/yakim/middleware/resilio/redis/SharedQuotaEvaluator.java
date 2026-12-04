package com.yakim.middleware.resilio.redis;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;

/**
 * 阻塞式共享配额客户端：把脚本结果翻译成判定，并负责把权威配置投影进 Redis。
 * 本类不做故障降级，降级由 {@link SharedQuotaGuard} 按规则声明的策略完成。
 */
public final class SharedQuotaEvaluator {
    /** 投影时表示「Redis 里还没有这条配置」。注意它与 PG 的「从未投影」哨兵值不是同一个数。 */
    public static final long ABSENT_EPOCH = -1;
    private final SharedQuotaKeys keys;
    private final SharedQuotaStore store;

    public SharedQuotaEvaluator(SharedQuotaKeys keys, SharedQuotaStore store) {
        this.keys = keys;
        this.store = store;
    }

    /**
     * @throws SharedQuotaUnavailableException 配置缺失或算法标签不符，需要迁移而非重试
     * @throws org.springframework.dao.DataAccessException Redis 不可用、超时或结果未知
     */
    public QuotaDecision decide(SharedQuotaRef ref, String subject) {
        String configKey = keys.configKey(ref);
        // 先完成参数校验与键编码，避免把「主体非法」误判成基础设施故障而走降级。
        String stateKey = keys.stateKey(ref, subject);
        return interpret(ref, store.evaluate(configKey, stateKey));
    }

    /** 阻塞与响应式路径共用同一份结果翻译，防止两侧对返回码的理解漂移。 */
    static QuotaDecision interpret(SharedQuotaRef ref, long[] result) {
        return switch ((int) result[0]) {
            case 1 -> new QuotaDecision.Allowed(result[1]);
            case 0 -> new QuotaDecision.Limited(SharedQuotaScripts.microsToNanos(result[1]));
            case -1 -> throw new SharedQuotaUnavailableException("CONFIG_MISSING: " + ref.displayName());
            case -2 -> throw new SharedQuotaUnavailableException(
                    "ALGORITHM_MIGRATION_REQUIRED: " + ref.displayName());
            default -> throw new IllegalStateException("未知脚本返回码: " + result[0]);
        };
    }

    /**
     * 投影权威配置。只有 epoch 严格递增才可能写入，SDK 缓存无法覆盖更新的配置。
     *
     * @param expectedEpoch 期望的现存 epoch；键不存在时传 {@link #ABSENT_EPOCH}
     */
    public PublishOutcome publish(SharedQuotaRef ref, SharedQuotaConfig next, long expectedEpoch) {
        long code = store.project(keys.configKey(ref), expectedEpoch, next);
        return switch ((int) code) {
            case 1 -> PublishOutcome.APPLIED;
            case -1 -> PublishOutcome.STALE;
            case -2 -> PublishOutcome.CONFLICT;
            default -> throw new IllegalStateException("未知投影返回码: " + code);
        };
    }

    public SharedQuotaKeys keys() {
        return keys;
    }

    /** 配置投影结果。STALE 与 CONFLICT 都必须由控制面读取现存 epoch 后重新决策，不能重试同一次写入。 */
    public enum PublishOutcome {
        APPLIED,
        /** 新 epoch 不大于现存，属于过期写入。 */
        STALE,
        /** 现存 epoch 与期望不一致，说明有并发写入。 */
        CONFLICT
    }
}
