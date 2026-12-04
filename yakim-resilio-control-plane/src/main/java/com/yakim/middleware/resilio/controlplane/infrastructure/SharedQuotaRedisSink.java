package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSink;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSpec;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator;
import com.yakim.middleware.resilio.redis.SharedQuotaUnavailableException;
import org.springframework.dao.DataAccessException;

/**
 * 把投影落到 Redis 的实现。判定结果与异常在这里收敛成四种投影结果，
 * 应用层因此不需要知道 Redis 的存在，也不需要在没有 Redis 的环境里无法测试。
 */
public final class SharedQuotaRedisSink implements SharedQuotaSink {
    private final SharedQuotaEvaluator evaluator;

    public SharedQuotaRedisSink(SharedQuotaEvaluator evaluator) {
        this.evaluator = evaluator;
    }

    @Override
    public Result apply(SharedQuotaSpec spec, long epoch, long expectedEpoch) {
        try {
            return switch (evaluator.publish(spec.ref(), spec.toConfig(epoch), toRedisExpected(expectedEpoch))) {
                case APPLIED -> Result.APPLIED;
                case STALE -> Result.STALE;
                case CONFLICT -> Result.CONFLICT;
            };
        } catch (DataAccessException | SharedQuotaUnavailableException failure) {
            // 保持待投影状态，下一轮重试；绝不在投影失败时把进度写成功。
            return Result.UNAVAILABLE;
        }
    }

    /**
     * 两套哨兵值必须在这里对齐：PG 用 {@code projected_epoch = 0} 表示「从未投影」，
     * 而 Redis 脚本要求「键不存在」时传 {@code -1}。直接把 0 传下去会被判成 CONFLICT。
     */
    private static long toRedisExpected(long expectedEpoch) {
        return expectedEpoch <= 0 ? SharedQuotaEvaluator.ABSENT_EPOCH : expectedEpoch;
    }
}
