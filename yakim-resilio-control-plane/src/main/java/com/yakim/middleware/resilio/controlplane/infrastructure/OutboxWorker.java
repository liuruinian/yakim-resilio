package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.controlplane.app.OutboxCoordinator;
import com.yakim.middleware.resilio.controlplane.domain.*;
import com.yakim.middleware.resilio.rule.protocol.*;
import org.springframework.context.annotation.Profile;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.yakim.middleware.resilio.controlplane.domain.LocalIntegration.*;

/**
 * 至少一次投递；PG fence 防回写，签名 revision 与 Nacos CAS 防远端旧写覆盖。
 */
@Component
@Profile("local-integration")
public class OutboxWorker {
    private final String owner = UUID.randomUUID().toString();
    private final AtomicReference<Map<String, Object>> active = new AtomicReference<>();
    private final OutboxCoordinator coordinator;
    private final ReleaseStore store;
    private final ReleaseTransport transport;
    private final LocalIntegration settings;
    private final boolean enabled;

    public OutboxWorker(OutboxCoordinator coordinator, ReleaseStore store, ReleaseTransport transport, LocalIntegration settings,
                        @Value("${resilio.local.outbox.enabled:true}") boolean enabled) {
        this.coordinator = coordinator;
        this.store = store;
        this.transport = transport;
        this.settings = settings;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 1000)
    public void dispatch() {
        if (!enabled || !settings.action().equals("serve")) return;
        Map<String, Object> task;
        try {
            task = coordinator.claim(owner);
        } catch (RuntimeException unavailable) {
            return;
        }
        if (task == null) return;
        active.set(task);
        String result = "RETRY";
        String reason = "TRANSPORT_UNAVAILABLE";
        try {
            var release = store.release(APP_ID, (String) task.get("releaseId"));
            var desired = RuleCodec.verify((String) release.get("envelope"), SCOPE, settings.trustedKeys());
            for (int attempt = 0; attempt < 3; attempt++) {
                if (active.get() != task) break;
                String remote = transport.read();
                if (remote == null) {
                    reason = "REMOTE_MISSING";
                    break;
                }
                var existing = RuleCodec.verify(remote, SCOPE, settings.trustedKeys()).envelope();
                if (existing.revision() > desired.envelope().revision()) {
                    result = "OBSOLETE";
                    reason = "NEWER_REMOTE_REVISION";
                    break;
                }
                if (existing.revision() == desired.envelope().revision()) {
                    if (!existing.checksum().equals(desired.envelope().checksum())) reason = "REMOTE_REVISION_CONFLICT";
                    else {
                        result = "DONE";
                        reason = "READ_BACK_CONFIRMED";
                    }
                    break;
                }
                String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(remote.getBytes(StandardCharsets.UTF_8)));
                // 无论 true/false/结果未知，下轮均读回确认，不能仅凭投递返回值标记成功。
                try {
                    transport.compareAndSet(desired.wire(), md5);
                } catch (Exception unknown) {
                    reason = "UNKNOWN_WRITE_RESULT";
                }
            }
        } catch (RuleCodec.Rejected invalid) {
            reason = invalid.reason().name();
        } catch (Exception unavailable) {
            reason = "TRANSPORT_UNAVAILABLE";
        } finally {
            try {
                coordinator.finish(task, result, reason);
            } catch (RuntimeException databaseUnavailable) { /* 租约到期由其他工作者 read-back 接管。 */ }
            active.compareAndSet(task, null);
        }
    }

    @Scheduled(fixedDelay = 10000)
    public void renew() {
        Map<String, Object> task = active.get();
        if (task == null) return;
        try {
            if (!coordinator.renew(task)) active.compareAndSet(task, null);
        } catch (RuntimeException unavailable) {
            active.compareAndSet(task, null);
        }
    }
}
