package com.yakim.middleware.resilio.redis;

/**
 * Redis 中的权威配额参数。脚本每次读取该配置，SDK 绝不把自己缓存的旧阈值写回。
 * <p>
 * 精度约束：Lua 的 number 是双精度浮点，整型安全上限为 2^53。时间以微秒表示，
 * epoch 微秒约 1.8e15，仍在安全范围内；同时要求 {@code (burst-1)*step <= 2^52}，
 * 否则累加会丢精度。这条校验必须在写入前完成，不能依赖脚本运行期发现。
 */
public record SharedQuotaConfig(long epoch, long permits, long periodMicros, int burst, String tag) {
    private static final long SAFE_DEBT_LIMIT = 1L << 52;

    public SharedQuotaConfig {
        if (epoch < 0) throw new IllegalArgumentException("epoch 不得为负");
        if (permits <= 0) throw new IllegalArgumentException("permit 必须为正值");
        if (periodMicros <= 0) throw new IllegalArgumentException("周期必须为正值");
        if (burst <= 0) throw new IllegalArgumentException("burst 必须为正值");
        if (tag == null || tag.isBlank() || tag.length() > 32 || !tag.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("算法标签非法");
        }
        // 紧凑构造器内字段尚未赋值，必须用参数局部计算，不能调用 step()。
        long stepMicros = periodMicros / permits + (periodMicros % permits == 0 ? 0 : 1);
        if (stepMicros <= 0) throw new IllegalArgumentException("派生的步长非法");
        long debt;
        try {
            debt = Math.multiplyExact(stepMicros, burst - 1L);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("容忍债务溢出", overflow);
        }
        if (debt > SAFE_DEBT_LIMIT) throw new IllegalArgumentException("容忍债务超出 Lua 精确整数范围");
    }

    /** GCRA 步长（微秒），与内核纳秒实现保持同一向上取整口径。 */
    public long step() {
        return periodMicros / permits + (periodMicros % permits == 0 ? 0 : 1);
    }

    public long toleranceMicros() {
        return step() * (burst - 1L);
    }
}
