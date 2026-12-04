package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.security.ApprovalRolloutCheck;
import org.junit.jupiter.api.Test;

/** 审批开关的自洽性：只开 enforce-release 必须启动失败，而不是静默绕过审批。 */
class ApprovalRolloutCheckTest {

    @Test
    void enforceWithoutEnabledFailsFast() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> ApprovalRolloutCheck.validate(false, true));
        // 错误信息要能直接指向要改的那个键，否则运维只会看到「启动失败」。
        assertTrue(failure.getMessage().contains("resilio.approval.enabled"));
    }

    @Test
    void validCombinationsPass() {
        assertDoesNotThrow(() -> ApprovalRolloutCheck.validate(false, false));
        assertDoesNotThrow(() -> ApprovalRolloutCheck.validate(true, false));
        assertDoesNotThrow(() -> ApprovalRolloutCheck.validate(true, true));
    }
}
