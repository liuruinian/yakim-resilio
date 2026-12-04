package com.yakim.middleware.resilio.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 固定资源的本地准入：熔断 → 并发 → 速率 → Lease。
 * 由接入方按稳定资源预建并复用，禁止按请求、用户或原始 URL 创建。
 * 参数更新使用单资源短屏障；多资源一致性通过 {@link #stage} 与 {@link #commitAll} 两阶段完成。
 * 注入时钟和随机源必须线程安全；在屏障外采样，不在锁内执行外部回调。
 */
public final class LocalGuard {
    private final ConcurrencyGate gate;
    private final CircuitBreaker breaker;
    private final NanoClock clock;
    private final LongSupplier entropy;
    private final ReentrantLock barrier = new ReentrantLock();
    private final Admission.Rejected concurrencyRejection;
    private volatile PolicySnapshot snapshot;
    private GcraLimiter[] limiters;
    private long lastTime;

    public LocalGuard(LocalPolicy policy, NanoClock clock) {
        this(policy, clock, () -> ThreadLocalRandom.current().nextLong());
    }

    /**
     * 可注入确定性随机源，供恢复 jitter 的可重复测试使用。
     */
    public LocalGuard(LocalPolicy policy, NanoClock clock, LongSupplier entropy) {
        this.snapshot = new PolicySnapshot(0, policy);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.entropy = Objects.requireNonNull(entropy, "entropy");
        this.lastTime = clock.nanoTime();
        this.gate = new ConcurrencyGate(policy.maxConcurrentCalls());
        this.breaker = policy.circuitPolicy() == null ? null : new CircuitBreaker(policy.circuitPolicy());
        this.limiters = policy.rateRules().stream()
                .map(rule -> new GcraLimiter(rule.limit(), clock, lastTime)).toArray(GcraLimiter[]::new);
        this.concurrencyRejection = new Admission.Rejected(
                Admission.Reason.CONCURRENCY_LIMITED, policy.policyId(), 0);
    }

    /**
     * 数据流身份：资源键与策略 ID 不可热迁移，熔断启停也不在本批开放（否则会静默重置已 OPEN 的状态）。
     * 速率规则允许按 policyId 增删改与重排。
     */
    private static boolean sameIdentity(LocalPolicy old, LocalPolicy next) {
        return old.resourceKey().equals(next.resourceKey())
                && old.policyId().equals(next.policyId())
                && (old.circuitPolicy() == null) == (next.circuitPolicy() == null);
    }

    public Admission tryAcquire() {
        long sample = clock.nanoTime();
        long random = sampleEntropy();
        barrier.lock();
        try {
            long now = lastTime = normalized(sample);
            CircuitBreaker.Permit permit = breaker == null ? null : breaker.tryAcquire(now, random);
            if (breaker != null && permit == null) {
                return new Admission.Rejected(Admission.Reason.CIRCUIT_OPEN,
                        snapshot.policy().policyId(), breaker.retryAfter(now));
            }
            boolean occupied = false;
            boolean transferred = false;
            try {
                occupied = gate.tryAcquire();
                if (!occupied) return concurrencyRejection;
                for (int i = 0; i < limiters.length; i++) {
                    long wait = limiters[i].tryAcquireAt(now);
                    if (wait > 0) {
                        return new Admission.Rejected(Admission.Reason.RATE_LIMITED,
                                snapshot.policy().rateRules().get(i).policyId(), wait);
                    }
                }
                Admission result = new Admission.Allowed(new Lease(this, snapshot, permit, now));
                transferred = true;
                return result;
            } finally {
                // 后续拒绝或异常只退探针和并发；已经扣除的速率额度不退款。
                if (!transferred) {
                    if (occupied) gate.release();
                    if (breaker != null) breaker.abandon(permit);
                }
            }
        } finally {
            barrier.unlock();
        }
    }

    public LocalPolicy policy() {
        return snapshot.policy();
    }

    public PolicySnapshot snapshot() {
        return snapshot;
    }

    public int activeCalls() {
        return gate.activeCalls();
    }

    public CircuitStatus circuitStatus() {
        barrier.lock();
        try {
            return breaker == null ? new CircuitStatus(CircuitStatus.State.DISABLED, 0, 0, 0, 0, 0) : breaker.status();
        } finally {
            barrier.unlock();
        }
    }

    /** 两阶段更新结果；拒绝时快照不变。 */
    public sealed interface Stage {
        record Ready(StagedPolicy staged) implements Stage { }
        record Rejected(PolicyUpdate.Status status, PolicySnapshot snapshot) implements Stage { }
    }

    /**
     * 预检令牌：构造器私有，只能由同一 Guard 提交。提交前不改变任何运行状态，
     * 因此可以先对所有资源 stage，全部成功后再统一 commit，实现快照级全成或全不变。
     */
    public static final class StagedPolicy {
        private final LocalGuard owner;
        private final long expectedRevision;
        private final LocalPolicy policy;
        private final GcraLimiter[] limiters;
        private final CircuitWindow window;
        private final Object epoch;

        private StagedPolicy(LocalGuard owner, long expectedRevision, LocalPolicy policy,
                             GcraLimiter[] limiters, CircuitWindow window, Object epoch) {
            this.owner = owner;
            this.expectedRevision = expectedRevision;
            this.policy = policy;
            this.limiters = limiters;
            this.window = window;
            this.epoch = epoch;
        }

        public LocalPolicy policy() { return policy; }
    }

    /**
     * 预检并计算债务转换，但不安装。失败时不改变策略、revision、债务、占用与统计。
     * 速率规则按 policyId 匹配：已有规则保守迁移债务，新规则满桶起步，删除的规则丢弃其债务。
     */
    public Stage stage(long expectedRevision, LocalPolicy next) {
        barrier.lock();
        try {
            return stageLocked(expectedRevision, next);
        } finally {
            barrier.unlock();
        }
    }

    /** 调用方必须已持有本资源的屏障。 */
    private Stage stageLocked(long expectedRevision, LocalPolicy next) {
        Objects.requireNonNull(next, "next");
        if (expectedRevision < 0) throw new IllegalArgumentException("expectedRevision 不得为负");
        CircuitWindow preparedWindow = next.circuitPolicy() == null ? null : new CircuitWindow(next.circuitPolicy());
        long sample = clock.nanoTime();
        if (expectedRevision != snapshot.revision())
            return new Stage.Rejected(PolicyUpdate.Status.REVISION_CONFLICT, snapshot);
        if (snapshot.revision() == Long.MAX_VALUE)
            return new Stage.Rejected(PolicyUpdate.Status.REVISION_EXHAUSTED, snapshot);
        if (!sameIdentity(snapshot.policy(), next))
            return new Stage.Rejected(PolicyUpdate.Status.UNSUPPORTED_CHANGE, snapshot);
        long now = normalized(sample);
        var existing = new LinkedHashMap<String, GcraLimiter>(limiters.length);
        var currentRules = snapshot.policy().rateRules();
        for (int i = 0; i < limiters.length; i++) existing.put(currentRules.get(i).policyId(), limiters[i]);
        var prepared = new GcraLimiter[next.rateRules().size()];
        for (int i = 0; i < prepared.length; i++) {
            var rule = next.rateRules().get(i);
            var previous = existing.remove(rule.policyId());
            if (previous == null) {
                prepared[i] = new GcraLimiter(rule.limit(), clock, now);
                continue;
            }
            prepared[i] = previous.reconfigured(rule.limit(), now);
            if (prepared[i] == null) return new Stage.Rejected(PolicyUpdate.Status.DEBT_OVERFLOW, snapshot);
        }
        return new Stage.Ready(new StagedPolicy(this, expectedRevision, next, prepared, preparedWindow, new Object()));
    }

    /** 安装已预检的令牌；只在快照未被其他写者推进时成功，不做可能失败的转换。 */
    public long commit(StagedPolicy staged) {
        barrier.lock();
        try {
            return applyStaged(staged);
        } finally {
            barrier.unlock();
        }
    }

    /**
     * 多资源统一提交：按资源键排序后一次性锁住所有屏障，提交阶段不做网络、分配或可失败转换。
     * 并发请求要么看到全部旧参数，要么看到全部新参数；失败只能是调用方传入跨资源重复令牌。
     */
    public static Map<String, Long> commitAll(List<StagedPolicy> staged) {
        Objects.requireNonNull(staged, "staged");
        if (staged.isEmpty()) return Map.of();
        var ordered = new ArrayList<>(staged);
        ordered.sort(Comparator.comparing(token -> token.owner.policy().resourceKey()));
        for (int i = 1; i < ordered.size(); i++) {
            if (ordered.get(i).owner == ordered.get(i - 1).owner) {
                throw new IllegalArgumentException("同一资源不得重复提交");
            }
        }
        var locked = new ArrayList<ReentrantLock>(ordered.size());
        try {
            for (var token : ordered) {
                token.owner.barrier.lock();
                locked.add(token.owner.barrier);
            }
            var revisions = new LinkedHashMap<String, Long>(ordered.size() * 2);
            for (var token : ordered) revisions.put(token.owner.policy().resourceKey(), token.owner.applyStaged(token));
            return Collections.unmodifiableMap(revisions);
        } finally {
            for (int i = locked.size() - 1; i >= 0; i--) locked.get(i).unlock();
        }
    }

    /** 单资源便捷入口：在同一屏障内完成预检与安装，并发调用仍只有一个胜者。 */
    public PolicyUpdate update(long expectedRevision, LocalPolicy next) {
        barrier.lock();
        try {
            var stage = stageLocked(expectedRevision, next);
            if (stage instanceof Stage.Rejected rejected) return new PolicyUpdate(rejected.status(), snapshot);
            applyStaged(((Stage.Ready) stage).staged());
            return new PolicyUpdate(PolicyUpdate.Status.APPLIED, snapshot);
        } finally {
            barrier.unlock();
        }
    }

    /** 调用方必须已持有本资源的屏障。 */
    private long applyStaged(StagedPolicy staged) {
        if (staged.owner != this) throw new IllegalArgumentException("预检令牌不属于当前资源");
        if (snapshot.revision() != staged.expectedRevision) {
            throw new IllegalStateException("预检后版本已被推进，令牌失效");
        }
        if (breaker != null) breaker.reconfigure(staged.policy.circuitPolicy(), staged.window, staged.epoch);
        gate.reconfigure(staged.policy.maxConcurrentCalls());
        limiters = staged.limiters;
        var nextSnapshot = new PolicySnapshot(snapshot.revision() + 1, staged.policy);
        snapshot = nextSnapshot;
        return nextSnapshot.revision();
    }

    void complete(CircuitBreaker.Permit permit, long startedAt, Outcome result) {
        long sample;
        long random;
        try {
            sample = clock.nanoTime();
            random = sampleEntropy();
        } catch (RuntimeException | Error ex) {
            // 计时/随机源异常不产生成功统计，但真实已结束的占用必须释放。
            barrier.lock();
            try {
                if (breaker != null) breaker.abandon(permit);
            } finally {
                gate.release();
                barrier.unlock();
            }
            throw ex;
        }
        barrier.lock();
        try {
            long now = lastTime = normalized(sample);
            // 窗口按资源时间轴记账，耗时按真实完成采样计算，不能把迟到记账误判为慢调用。
            if (breaker != null) breaker.complete(permit, result, Math.max(0, sample - startedAt), now, random);
        } finally {
            gate.release();
            barrier.unlock();
        }
    }

    private long sampleEntropy() {
        return breaker == null ? 0 : entropy.getAsLong();
    }

    private long normalized(long sample) {
        // 线程采样先后与取得屏障的顺序可能不同；迟到采样不能让资源时间轴回拨。
        return sample - lastTime >= 0 ? sample : lastTime;
    }
}
