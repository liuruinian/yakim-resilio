package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.app.SharedQuotaService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 共享配额的定时投影驱动。
 * <p>
 * 此前投影只能靠人显式触发（控制台按钮或 API），「保存后忘了投影」会让权威长期停在旧版本。
 * 这里用固定间隔补齐：默认关闭，必须显式打开 {@code resilio.shared-quota.projection.enabled}。
 * <p>
 * 多副本下每个实例都会跑投影：判定本身由 Lua 的 epoch CAS 兜底（CONFLICT/STALE 可安全重试），
 * 并发投影只是噪音不是错误；不需要分布式锁。
 * <p>
 * 投影失败（Redis 不可用等）不打断调度：失败已经以 projection_reason 留在表里，这里只记日志。
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.shared-quota", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "resilio.shared-quota.projection", name = "enabled", havingValue = "true")
public class SharedQuotaProjectionSchedulingConfiguration {

    @Bean
    public SharedQuotaProjectionDriver sharedQuotaProjectionDriver(
            SharedQuotaService quotas, ObjectProvider<MeterRegistry> registry) {
        return new SharedQuotaProjectionDriver(quotas, registry.getIfAvailable());
    }

    /** 驱动本体：独立成类是为了让单测可以直接调方法，不依赖调度器。 */
    public static final class SharedQuotaProjectionDriver {
        private static final Logger LOG = LoggerFactory.getLogger(SharedQuotaProjectionDriver.class);

        private final SharedQuotaService quotas;
        private final MeterRegistry registry;

        public SharedQuotaProjectionDriver(SharedQuotaService quotas) {
            this(quotas, null);
        }

        public SharedQuotaProjectionDriver(SharedQuotaService quotas, MeterRegistry registry) {
            this.quotas = quotas;
            this.registry = registry;
        }

        /**
         * 固定间隔投影所有待投影配额。
         * 失败必须吞掉并记日志：投影失败已经在表里留了投影原因，抛出只会杀调度线程，
         * 让后续所有间隔都不再执行——那才是真正的静默失效。
         */
        @Scheduled(
                fixedDelayString = "${resilio.shared-quota.projection.fixed-delay:15s}",
                initialDelayString = "${resilio.shared-quota.projection.initial-delay:5s}")
        public void projectPending() {
            try {
                Map<String, Object> result = quotas.project(50);
                int unavailable = number(result, "unavailable");
                int conflict = number(result, "conflict");
                if (unavailable > 0 || conflict > 0) {
                    // 不可用的要能被运维看见：日志是即时信号，指标是长期趋势——两者都要。
                    LOG.warn("共享配额定时投影：unavailable={} conflict={} applied={} stale={}",
                            unavailable, conflict, number(result, "applied"), number(result, "stale"));
                    countFailures("UNAVAILABLE", unavailable);
                    countFailures("CONFLICT", conflict);
                } else {
                    LOG.debug("共享配额定时投影完成：{}", result);
                }
            } catch (RuntimeException failure) {
                LOG.error("共享配额定时投影失败（下次间隔仍会重试）", failure);
            }
        }

        private void countFailures(String reason, int count) {
            if (registry != null && count > 0) {
                registry.counter("resilio.shared.quota.projection.failures", "reason", reason)
                        .increment(count);
            }
        }

        private static int number(Map<String, Object> result, String key) {
            Object value = result.get(key);
            return value instanceof Number n ? n.intValue() : 0;
        }
    }
}
