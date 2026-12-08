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
            Result result = publish(spec, epoch, toRedisExpected(expectedEpoch));
            if (result == Result.CONFLICT && expectedEpoch > 0) {
                // Redis 可能被清空而 PG 游标还停在旧值（重启丢内存数据就会这样），
                // 此时期望值永远对不上，投影会永久 CONFLICT。
                // 用 ABSENT 重试一次：**只有键真的不存在**才能写入；
                // 若 Redis 里是更新版本，这次仍然 CONFLICT，不会覆盖。
                return publish(spec, epoch, SharedQuotaEvaluator.ABSENT_EPOCH);
            }
            return result;
        } catch (DataAccessException | SharedQuotaUnavailableException failure) {
            // 保持待投影状态，下一轮重试；绝不在投影失败时把进度写成成功。
            return Result.UNAVAILABLE;
        }
    }
    
    private Result publish(SharedQuotaSpec spec, long epoch, long expected) {
        return switch (evaluator.publish(spec.ref(), spec.toConfig(epoch), expected)) {
            case APPLIED -> Result.APPLIED;
            case STALE -> Result.STALE;
            case CONFLICT -> Result.CONFLICT;
        };
    }

    /**
     * 两套哨兵值必须在这里对齐：PG 用 {@code projected_epoch = 0} 表示「从未投影」，
     * 而 Redis 脚本要求「键不存在」时传 {@code -1}。直接把 0 传下去会被判成 CONFLICT。
     */
    private static long toRedisExpected(long expectedEpoch) {
        return expectedEpoch <= 0 ? SharedQuotaEvaluator.ABSENT_EPOCH : expectedEpoch;
    }
}
