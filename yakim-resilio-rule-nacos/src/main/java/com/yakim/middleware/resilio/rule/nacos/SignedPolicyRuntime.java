package com.yakim.middleware.resilio.rule.nacos;

import com.yakim.middleware.resilio.core.*;
import com.yakim.middleware.resilio.rule.protocol.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 单写者发布应用器；业务入口只读 Guard，不暴露第二个参数更新通道。
 * 一份快照包含多个资源时先全部预检、再统一提交，任何资源失败均不改变现有状态。
 */
public final class SignedPolicyRuntime {
    private final RuleDocument.Scope scope;
    private final Map<String, PublicKey> keys;
    private final Path cache;
    private final NanoClock clock;
    private volatile long minimumRevision;
    private volatile Applied current;
    private volatile String lastReason = "NO_VALID_RULE";
    private boolean persisted;
    private volatile boolean restoredFromCache;

    public SignedPolicyRuntime(RuleDocument.Scope scope, Map<String, PublicKey> keys, Path cache, long minimumRevision, NanoClock clock) {
        this.scope = Objects.requireNonNull(scope);
        this.keys = Map.copyOf(keys);
        this.cache = Objects.requireNonNull(cache);
        this.clock = Objects.requireNonNull(clock);
        if (minimumRevision < 0) throw new IllegalArgumentException("最低版本不得为负");
        this.minimumRevision = minimumRevision;
    }

    private static String readBounded(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            return RuleCodec.utf8(input.readNBytes(RuleCodec.MAX_BYTES + 1));
        }
    }

    public synchronized void requireRevision(long revision) {
        minimumRevision = Math.max(minimumRevision, revision);
    }

    public synchronized Result restore(Path seed) {
        if (Files.exists(cache)) {
            try {
                apply(readBounded(cache));
                restoredFromCache = current != null;
            } catch (IOException | RuntimeException ex) {
                lastReason = "INVALID_CACHE";
            }
        }
        if (seed != null && Files.exists(seed)) {
            try {
                String wire = readBounded(seed);
                var candidate = RuleCodec.verify(wire, scope, keys);
                if (current == null || candidate.envelope().revision() > current.revision()) apply(wire);
            } catch (IOException | RuntimeException ex) {
                if (current == null) lastReason = "INVALID_SEED";
            }
        }
        return current == null ? null : persistAndReport();
    }

    public boolean restoredFromCache() {
        return restoredFromCache;
    }

    public synchronized Result apply(String wire) {
        RuleCodec.Verified verified;
        try {
            verified = RuleCodec.verify(wire, scope, keys);
        } catch (RuleCodec.Rejected rejected) {
            lastReason = rejected.reason().name();
            try {
                var untrusted = RuleCodec.read(wire, RuleEnvelope.class);
                if (!untrusted.scope().equals(scope)) return null;
                return new Result(untrusted.revision(), untrusted.checksum(), "REJECTED", lastReason, localRevision());
            } catch (RuntimeException malformed) {
                return null;
            }
        }
        RuleEnvelope envelope = verified.envelope();
        if (envelope.revision() < minimumRevision || (current != null && envelope.revision() < current.revision())) {
            return reject(envelope, "STALE_REVISION");
        }
        if (current != null && envelope.revision() == current.revision()) {
            if (!envelope.checksum().equals(current.checksum())) return reject(envelope, "REVISION_CONFLICT");
            lastReason = "APPLIED";
            return persistAndReport();
        }
        Planned planned;
        try {
            planned = plan(verified.document());
        } catch (StageRejected rejected) {
            return reject(envelope, rejected.getMessage());
        } catch (RuntimeException failure) {
            return reject(envelope, "APPLY_FAILED");
        }
        Map<String, Serving> next = planned.resources();
        try {
            var revisions = LocalGuard.commitAll(planned.staged());
            for (var entry : revisions.entrySet()) {
                var serving = next.get(entry.getKey());
                next.put(entry.getKey(), new Serving(serving.guard(), entry.getValue()));
            }
        } catch (RuntimeException failure) {
            // 预检通过后提交不应失败；走到这里说明不变量被破坏，必须显式暴露而不能假装成功。
            return reject(envelope, "APPLY_PARTIAL");
        }
        current = new Applied(envelope.revision(), envelope.checksum(), wire, Map.copyOf(next));
        persisted = false;
        lastReason = "APPLIED";
        return persistAndReport();
    }

    /** 全部资源预检成功后才返回；任一资源失败则整份快照不生效。 */
    private Planned plan(RuleDocument document) {
        var resources = new LinkedHashMap<String, Serving>();
        var staged = new ArrayList<LocalGuard.StagedPolicy>();
        var active = current;
        for (var resource : document.policies()) {
            var policy = resource.compile();
            var existing = active == null ? null : active.resources().get(resource.resourceKey());
            if (existing == null) {
                // 新增资源：没有债备，直接满桶起步。
                resources.put(resource.resourceKey(), new Serving(new LocalGuard(policy, clock), 0));
                continue;
            }
            var stage = existing.guard().stage(existing.localRevision(), policy);
            if (stage instanceof LocalGuard.Stage.Rejected rejected) {
                throw new StageRejected(rejected.status().name());
            }
            staged.add(((LocalGuard.Stage.Ready) stage).staged());
            resources.put(resource.resourceKey(), existing);
        }
        return new Planned(resources, staged);
    }

    /**
     * 重报只补持久化/ACK，绝不再次更新 Guard。
     */
    public synchronized Result retryApplied() {
        return current == null ? null : persistAndReport();
    }

    /** 按资源键取额；快照就绪但不包含该资源时视为无有效规则。 */
    public Admission tryAcquire(String resourceKey) {
        Applied active = current;
        if (active == null || active.revision() < minimumRevision) {
            throw new IllegalStateException("NO_VALID_RULE");
        }
        Serving serving = active.resources().get(resourceKey);
        if (serving == null) throw new IllegalStateException("NO_VALID_RULE");
        return serving.guard().tryAcquire();
    }

    /** 当前快照包含的资源键；未就绪时为空集。 */
    public Set<String> resourceKeys() {
        Applied active = current;
        return active == null ? Set.of() : active.resources().keySet();
    }

    public View view() {
        Applied active = current;
        return active == null ? new View(-1, "", -1, false, lastReason, 0)
                : new View(active.revision(), active.checksum(), localRevision(),
                active.revision() >= minimumRevision, lastReason, active.resources().size());
    }

    private Result persistAndReport() {
        if (!persisted) {
            try {
                persist(current.wire());
                persisted = true;
                if (lastReason.equals("PERSISTENCE_FAILED")) lastReason = "APPLIED";
            } catch (IOException | RuntimeException failure) {
                lastReason = "PERSISTENCE_FAILED";
                return new Result(current.revision(), current.checksum(), "REJECTED", lastReason, localRevision());
            }
        }
        return appliedResult();
    }

    private Result appliedResult() {
        return new Result(current.revision(), current.checksum(), "APPLIED", "APPLIED", localRevision());
    }

    private Result reject(RuleEnvelope envelope, String reason) {
        lastReason = reason;
        return new Result(envelope.revision(), envelope.checksum(), "REJECTED", reason, localRevision());
    }

    private long localRevision() {
        // 多资源时以最大本地 revision 作为诊断值；单资源行为与之前一致。
        long maximum = -1;
        Applied active = current;
        if (active == null) return maximum;
        for (var serving : active.resources().values()) maximum = Math.max(maximum, serving.localRevision());
        return maximum;
    }

    private void persist(String wire) throws IOException {
        Path parent = cache.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path temp = parent.resolve(cache.getFileName() + ".tmp");
        try (FileChannel file = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer content = ByteBuffer.wrap(wire.getBytes(StandardCharsets.UTF_8));
            while (content.hasRemaining()) file.write(content);
            file.force(true);
        }
        Files.move(temp, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // Linux 联调 PVC 上同步目录项；Windows 不支持目录 FileChannel，缓存仍须启动时重新验签。
        if (!System.getProperty("os.name").startsWith("Windows")) {
            try (FileChannel directory = FileChannel.open(parent, StandardOpenOption.READ)) {
                directory.force(true);
            }
        }
    }

    public record View(long revision, String checksum, long localRevision, boolean ready, String lastReason,
                       int resourceCount) {
    }

    public record Result(long revision, String checksum, String result, String reason, long localRevision) {
    }

    private record Serving(LocalGuard guard, long localRevision) {
    }

    private record Planned(Map<String, Serving> resources, List<LocalGuard.StagedPolicy> staged) {
    }

    private record Applied(long revision, String checksum, String wire, Map<String, Serving> resources) {
    }

    /** 预检拒绝：携带 core 给出的稳定状态名，不对外暴露堆栈。 */
    private static final class StageRejected extends RuntimeException {
        StageRejected(String status) {
            super(status, null, false, false);
        }
    }
}
