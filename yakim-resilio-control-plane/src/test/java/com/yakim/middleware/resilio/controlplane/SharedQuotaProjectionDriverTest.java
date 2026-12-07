package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yakim.middleware.resilio.controlplane.app.SharedQuotaService;
import com.yakim.middleware.resilio.controlplane.infrastructure.SharedQuotaProjectionSchedulingConfiguration.SharedQuotaProjectionDriver;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 定时投影驱动：单测直接调方法，不依赖调度器。
 * 关键不变量：投影异常不能往外抛——抛出会杀调度线程，后续所有间隔都不再执行。
 */
class SharedQuotaProjectionDriverTest {

    @Test
    void drivesProjectionWithTheSharedService() {
        SharedQuotaService service = mock(SharedQuotaService.class);
        when(service.project(50)).thenReturn(Map.of("applied", 1, "stale", 0, "conflict", 0, "unavailable", 0));

        new SharedQuotaProjectionDriver(service).projectPending();

        verify(service).project(50);
    }

    @Test
    void projectionFailureIsSwallowedSoSchedulingSurvives() {
        SharedQuotaService service = mock(SharedQuotaService.class);
        when(service.project(50)).thenThrow(new IllegalStateException("redis down"));

        // 下一次间隔仍会被执行——这是与「静默失效」相反的行为，必须钉住。
        assertDoesNotThrow(() -> new SharedQuotaProjectionDriver(service).projectPending());
        verify(service).project(50);
    }
}