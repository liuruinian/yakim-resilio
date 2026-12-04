package com.yakim.middleware.resilio.core;

import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * 固定资源的本地准入：熔断 → 并发 → 速率 → Lease。
 * 由接入方按稳定资源预建并复用，禁止按请求、用户或原始 URL 创建。
 * 参数更新使用单资源短屏障，不包含 subject、OBSERVE、远端发布或共享配额。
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

    private static boolean sameIdentity(LocalPolicy old, LocalPolicy next) {
        if (!old.resourceKey().equals(next.resourceKey()) || !old.policyId().equals(next.policyId())
                || (old.circuitPolicy() == null) != (next.circuitPolicy() == null)
                || old.rateRules().size() != next.rateRules().size()) return false;
        for (int i = 0; i < old.rateRules().size(); i++) {
            if (!old.rateRules().get(i).policyId().equals(next.rateRules().get(i).policyId())) return false;
        }
        return true;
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

    /**
     * 同资源、同规则身份的参数更新；所有转换成功后才一起安装，不执行远端发布。
     */
    public PolicyUpdate update(long expectedRevision, LocalPolicy next) {
        Objects.requireNonNull(next, "next");
        if (expectedRevision < 0) throw new IllegalArgumentException("expectedRevision 不得为负");
        CircuitWindow preparedWindow = next.circuitPolicy() == null ? null : new CircuitWindow(next.circuitPolicy());
        Object nextEpoch = new Object();
        long sample = clock.nanoTime();
        barrier.lock();
        try {
            if (expectedRevision != snapshot.revision()) return rejectedUpdate(PolicyUpdate.Status.REVISION_CONFLICT);
            if (!sameIdentity(snapshot.policy(), next)) return rejectedUpdate(PolicyUpdate.Status.UNSUPPORTED_CHANGE);
            if (snapshot.revision() == Long.MAX_VALUE) return rejectedUpdate(PolicyUpdate.Status.REVISION_EXHAUSTED);
            long now = normalized(sample);
            var prepared = new GcraLimiter[limiters.length];
            for (int i = 0; i < prepared.length; i++) {
                prepared[i] = limiters[i].reconfigured(next.rateRules().get(i).limit(), now);
                if (prepared[i] == null) return rejectedUpdate(PolicyUpdate.Status.DEBT_OVERFLOW);
            }
            var nextSnapshot = new PolicySnapshot(snapshot.revision() + 1, next);
            var result = new PolicyUpdate(PolicyUpdate.Status.APPLIED, nextSnapshot);
            // 从此处开始均为已校验的状态安装，不再执行外部回调或可能溢出的转换。
            if (breaker != null) breaker.reconfigure(next.circuitPolicy(), preparedWindow, nextEpoch);
            gate.reconfigure(next.maxConcurrentCalls());
            limiters = prepared;
            lastTime = now;
            snapshot = nextSnapshot;
            return result;
        } finally {
            barrier.unlock();
        }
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

    private PolicyUpdate rejectedUpdate(PolicyUpdate.Status reason) {
        return new PolicyUpdate(reason, snapshot);
    }
}
