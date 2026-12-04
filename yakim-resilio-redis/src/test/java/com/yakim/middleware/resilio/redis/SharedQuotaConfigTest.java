package com.yakim.middleware.resilio.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SharedQuotaConfigTest {
    @Test
    void stepRoundsUpLikeTheLocalKernel() {
        // 1 秒 3 次：本地内核 intervalNanos 向上取整，这里步长同样向上取整到 333334 微秒。
        SharedQuotaConfig config = new SharedQuotaConfig(1, 3, 1_000_000, 3, "gcra");
        assertEquals(333_334, config.step());
        assertEquals(666_668, config.toleranceMicros());
    }

    @Test
    void exactDivisionDoesNotAddAnExtraMicrosecond() {
        assertEquals(200_000, new SharedQuotaConfig(1, 5, 1_000_000, 1, "gcra").step());
    }

    @Test
    void rejectsDebtBeyondLuaExactIntegerRange() {
        // 步长 1000 秒、突发 500 万次：容忍债务约 5e15 微秒，超过 2^52，Lua 双精度会静默丢精度。
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> new SharedQuotaConfig(1, 1, 1_000_000_000, 5_000_000, "gcra"));
        assertTrue(failure.getMessage().contains("精确整数"));
    }

    @Test
    void rejectsIllegalParameters() {
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaConfig(-1, 1, 1, 1, "gcra"));
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaConfig(0, 0, 1, 1, "gcra"));
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaConfig(0, 1, 0, 1, "gcra"));
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaConfig(0, 1, 1, 0, "gcra"));
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaConfig(0, 1, 1, 1, " "));
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaConfig(0, 1, 1, 1, "sliding window"));
    }
}
