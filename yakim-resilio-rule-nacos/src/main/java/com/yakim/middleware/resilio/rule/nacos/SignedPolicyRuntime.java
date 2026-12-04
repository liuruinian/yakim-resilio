package com.yakim.middleware.resilio.rule.nacos;

import com.yakim.middleware.resilio.core.*;
import com.yakim.middleware.resilio.rule.protocol.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.PublicKey;
import java.util.Map;
import java.util.Objects;

/**
 * 单写者发布应用器；业务入口只读 Guard，不暴露第二个参数更新通道。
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
        LocalGuard guard;
        long localRevision;
        try {
            if (current == null) {
                guard = new LocalGuard(verified.document().compile(), clock);
                localRevision = 0;
            } else {
                guard = current.guard();
                var update = guard.update(current.localRevision(), verified.document().compile());
                if (!update.applied()) return reject(envelope, update.status().name());
                localRevision = update.snapshot().revision();
            }
        } catch (RuntimeException failure) {
            return reject(envelope, "APPLY_FAILED");
        }
        current = new Applied(envelope.revision(), envelope.checksum(), wire, guard, localRevision);
        persisted = false;
        lastReason = "APPLIED";
        return persistAndReport();
    }

    /**
     * 重报只补持久化/ACK，绝不再次更新 Guard。
     */
    public synchronized Result retryApplied() {
        return current == null ? null : persistAndReport();
    }

    public Admission tryAcquire() {
        Applied active = current;
        if (active == null || active.revision() < minimumRevision) {
            throw new IllegalStateException("NO_VALID_RULE");
        }
        return active.guard().tryAcquire();
    }

    public View view() {
        Applied active = current;
        return active == null ? new View(-1, "", -1, false, lastReason)
                : new View(active.revision(), active.checksum(), active.localRevision(),
                active.revision() >= minimumRevision, lastReason);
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
        return current == null ? -1 : current.localRevision();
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

    public record View(long revision, String checksum, long localRevision, boolean ready, String lastReason) {
    }

    public record Result(long revision, String checksum, String result, String reason, long localRevision) {
    }

    private record Applied(long revision, String checksum, String wire, LocalGuard guard, long localRevision) {
    }
}
