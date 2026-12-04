package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.*;
import com.yakim.middleware.resilio.rule.protocol.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

import static com.yakim.middleware.resilio.controlplane.domain.LocalIntegration.*;
import static com.yakim.middleware.resilio.controlplane.domain.CommandRejected.Kind.*;

/**
 * 事务内创建不可变发布、冻结目标、审计和 Outbox；网络交给事务外 worker。
 */
@Service
@Profile("local-integration")
public class PublicationService {
    /** 与审批提交时的 action 对齐；改名字等于让旧审批单失效，属于有意的破坏性变更。 */
    public static final String ACTION_CREATE = "release:create";
    public static final String ACTION_ROLLBACK = "release:rollback";
    private final ReleaseStore store;
    private final LocalIntegration settings;
    /** 未开启审批时为 null：默认行为与既有发布流程完全一致。 */
    private final ReleaseApprovalGate approvalGate;

    public PublicationService(ReleaseStore store, LocalIntegration settings,
                              @org.springframework.lang.Nullable ReleaseApprovalGate approvalGate) {
        this.store = store;
        this.settings = settings;
        this.approvalGate = approvalGate;
    }

    private static void validate(RuleDocument.Scope scope, String key, long expected, String reason) {
        if (!SCOPE.equals(scope)) throw new CommandRejected(FORBIDDEN, "SCOPE_MISMATCH");
        if (key == null || !key.matches("[A-Za-z0-9._-]{1,128}") || expected < 0 || reason == null || reason.isBlank()
                || reason.length() > 256 || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new CommandRejected(INVALID, "INVALID_COMMAND");
        }
    }

    private static Map<String, Object> required(Map<String, Object> row) {
        if (row == null) throw new CommandRejected(NOT_FOUND, "NOT_FOUND");
        return row;
    }

    @Transactional
    public Map<String, Object> create(String key, Create command) {
        validate(command.scope(), key, command.expectedRevision(), command.reason());
        String commandHash = RuleCodec.sha256(RuleCodec.write(command));
        // 审批的是这条命令本身（含 expectedRevision 与 body），而不是「准备发一版」。
        requireApproval(ACTION_CREATE, commandHash);
        return publish(key, command.expectedRevision(), command.policy(), command.reason(), "CREATE", commandHash);
    }

    @Transactional
    public Map<String, Object> rollback(String sourceId, String key, Rollback command) {
        UUID.fromString(sourceId);
        validate(command.scope(), key, command.expectedRevision(), command.reason());
        var source = required(store.release(APP_ID, sourceId));
        String commandHash = RuleCodec.sha256(sourceId + "\n" + RuleCodec.write(command));
        requireApproval(ACTION_ROLLBACK, commandHash);
        return publish(key, command.expectedRevision(), RuleCodec.read((String) source.get("payload"), RuleDocument.class),
                command.reason(), "ROLLBACK", commandHash);
    }

    /** 审批闸门只在开启时存在；未开启时不检查，也不静默假装检查过。 */
    private void requireApproval(String action, String payloadHash) {
        if (approvalGate != null) approvalGate.requireApproved(action, APP_ID, payloadHash);
    }

    private Map<String, Object> publish(String key, long expected, RuleDocument policy, String reason, String action, String commandHash) {
        var app = required(store.lockApplication(APP_ID));
        var duplicate = store.idempotent(APP_ID, key);
        if (duplicate != null) {
            if (!duplicate.get("commandHash").equals(commandHash))
                throw new CommandRejected(CONFLICT, "IDEMPOTENCY_CONFLICT");
            return summary(duplicate);
        }
        if (!Boolean.TRUE.equals(app.get("initialized"))) throw new CommandRejected(NOT_READY, "NOT_INITIALIZED");
        long previous = ((Number) app.get("revision")).longValue();
        if (expected != previous) throw new CommandRejected(CONFLICT, "REVISION_CONFLICT");
        if (previous == Long.MAX_VALUE) throw new CommandRejected(CONFLICT, "REVISION_EXHAUSTED");
        // 快照内允许增删资源与调整规则；差异写入审计，便于回滚与追责。
        var previousDocument = RuleCodec.read((String) required(store.revision(APP_ID, previous)).get("payload"), RuleDocument.class);
        var nextResources = policy.compileAll();
        var before = new TreeSet<>(previousDocument.compileAll().keySet());
        var added = new TreeSet<>(nextResources.keySet());
        added.removeAll(before);
        var removed = new TreeSet<>(before);
        removed.removeAll(nextResources.keySet());
        String detail = added.isEmpty() && removed.isEmpty() ? reason
                : reason + " | +" + added + " -" + removed;
        if (detail.length() > 256) detail = detail.substring(0, 256);
        long revision = previous + 1;
        Map<String, Object> row = newRelease(revision, key, commandHash, policy);
        store.insertRelease(row);
        store.advance(APP_ID, revision);
        store.freezeTargets(APP_ID, (String) row.get("id"));
        store.enqueue(row);
        store.audit(Map.of("appId", APP_ID, "actor", "local-admin", "action", action,
                "releaseId", row.get("id"), "detail", detail));
        return Map.of("id", row.get("id"), "revision", revision, "checksum", row.get("checksum"), "status", "PUBLISHING");
    }

    @Transactional
    public Map<String, Object> prepareSeed(RuleDocument document) {
        store.bootstrap(Map.of("id", APP_ID, "workspace", SCOPE.workspace(), "environment", SCOPE.environment(), "application", SCOPE.application()));
        var app = store.lockApplication(APP_ID);
        long revision = ((Number) app.get("revision")).longValue();
        var existing = store.revision(APP_ID, revision);
        if (existing != null) return existing;
        var row = newRelease(0, "bootstrap-v1", RuleCodec.sha256(RuleCodec.write(document)), document);
        store.insertRelease(row);
        store.audit(Map.of("appId", APP_ID, "actor", "bootstrap-job", "action", "SEED_PREPARED",
                "releaseId", row.get("id"), "detail", row.get("checksum")));
        return store.revision(APP_ID, 0);
    }

    @Transactional
    public void finishSeed(String releaseId) {
        store.lockApplication(APP_ID);
        store.initialized(APP_ID);
        store.delivery(releaseId, "DELIVERED");
    }

    public Map<String, Object> get(String id) {
        UUID.fromString(id);
        var release = required(store.release(APP_ID, id));
        var targets = store.targets(id);
        long applied = targets.stream().filter(t -> "APPLIED".equals(t.get("state"))).count();
        boolean rejected = targets.stream().anyMatch(t -> "REJECTED".equals(t.get("state")));
        String delivery = (String) release.get("delivery");
        String status = "PUBLISHING";
        if ("FAILED".equals(delivery)) status = "FAILED";
        else if ("OBSOLETE".equals(delivery)) status = "PARTIAL";
        else if (!targets.isEmpty() && applied == targets.size() && "DELIVERED".equals(delivery)) status = "APPLIED";
        else if (rejected || Boolean.TRUE.equals(release.get("expired"))) status = "PARTIAL";
        return Map.of("id", id, "revision", release.get("revision"), "checksum", release.get("checksum"),
                "delivery", delivery, "status", status, "targetCount", targets.size(), "appliedCount", applied, "targets", targets);
    }

    public List<Map<String, Object>> instances() {
        return store.instances(APP_ID);
    }

    public List<Map<String, Object>> audits() {
        return store.audits(APP_ID);
    }

    private Map<String, Object> newRelease(long revision, String key, String commandHash, RuleDocument policy) {
        var envelope = RuleCodec.sign(SCOPE, revision, policy, KEY_ID, settings.privateKey());
        return Map.of("id", UUID.randomUUID().toString(), "outboxId", UUID.randomUUID().toString(), "appId", APP_ID,
                "revision", revision, "key", key, "commandHash", commandHash, "payload", RuleCodec.write(policy),
                "envelope", RuleCodec.write(envelope), "checksum", envelope.checksum());
    }

    private Map<String, Object> summary(Map<String, Object> row) {
        return Map.of("id", row.get("id"), "revision", row.get("revision"), "checksum", row.get("checksum"));
    }

    public record Create(RuleDocument.Scope scope, long expectedRevision, RuleDocument policy, String reason) {
        public Create {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(policy);
            Objects.requireNonNull(reason);
        }
    }

    public record Rollback(RuleDocument.Scope scope, long expectedRevision, String reason) {
        public Rollback {
            Objects.requireNonNull(scope);
            Objects.requireNonNull(reason);
        }
    }
}
