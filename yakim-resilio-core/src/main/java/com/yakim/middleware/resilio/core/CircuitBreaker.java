package com.yakim.middleware.resilio.core;

import static com.yakim.middleware.resilio.core.CircuitStatus.State.*;

/**
 * 资源屏障内的状态机；物理探针占用独立于 epoch，不因恢复或重配置清零。
 */
final class CircuitBreaker {
    private CircuitPolicy policy;
    private CircuitWindow window;
    private CircuitStatus.State state = CLOSED;
    private Object epoch = new Object();
    private long deadline;
    private int physicalProbes;
    private int currentProbes;
    private int successes;
    CircuitBreaker(CircuitPolicy policy) {
        this.policy = policy;
        this.window = new CircuitWindow(policy);
    }

    Permit tryAcquire(long now, long entropy) {
        if (state == HALF_OPEN && now - deadline >= 0) open(now, entropy);
        if (state == OPEN) {
            if (now - deadline < 0) return null;
            state = HALF_OPEN;
            newEpoch();
            deadline = now + policy.halfOpenMaxDuration().toNanos();
        }
        if (state == CLOSED) {
            window.advance(now);
            if (window.shouldOpen(policy)) {
                open(now, entropy);
                return null;
            }
            return new Permit(epoch, false);
        }
        int max = policy.halfOpenMaxCalls();
        if (physicalProbes >= max || successes + currentProbes >= max) return null;
        var permit = new Permit(epoch, true);
        physicalProbes++;
        currentProbes++;
        return permit;
    }

    /**
     * 准入失败、未执行业务或无法计时，只归还占用，不制造成功样本。
     */
    void abandon(Permit permit) {
        if (permit == null || !permit.probe()) return;
        physicalProbes--;
        if (permit.epoch() == epoch) currentProbes--;
    }

    void complete(Permit permit, Outcome result, long elapsed, long now, long entropy) {
        abandon(permit);
        if (state == HALF_OPEN && now - deadline >= 0) open(now, entropy);
        if (permit.epoch() != epoch || (result != Outcome.SUCCESS && result != Outcome.FAILURE)) return;
        boolean failure = result == Outcome.FAILURE;
        boolean slow = elapsed >= policy.slowCallDuration().toNanos();
        if (state == HALF_OPEN) {
            if (failure || slow) {
                open(now, entropy);
            } else if (++successes == policy.halfOpenMaxCalls()) {
                state = CLOSED;
                newEpoch();
                window.clear();
            }
        } else if (state == CLOSED) {
            if (!window.record(now, failure, slow) || window.shouldOpen(policy)) open(now, entropy);
        }
    }

    long retryAfter(long now) {
        return state == OPEN ? Math.max(0, deadline - now) : 0;
    }

    void reconfigure(CircuitPolicy next, CircuitWindow preparedWindow, Object nextEpoch) {
        if (policy.equals(next)) return;
        if (policy.windowType() != next.windowType() || policy.windowSize() != next.windowSize()
                || !policy.bucketDuration().equals(next.bucketDuration())
                || !policy.slowCallDuration().equals(next.slowCallDuration())) {
            window = preparedWindow;
        }
        policy = next;
        epoch = nextEpoch;
        currentProbes = successes = 0;
        // 保持 OPEN/HALF_OPEN 状态、本轮截止时间和所有旧代物理探针。
    }

    CircuitStatus status() {
        return new CircuitStatus(state, window.calls(), window.failures(), window.slowCalls(), physicalProbes, successes);
    }

    private void open(long now, long entropy) {
        state = OPEN;
        newEpoch();
        long jitter = Math.floorMod(entropy, policy.openJitter().toNanos() + 1);
        deadline = now + policy.openDuration().toNanos() + jitter;
    }

    private void newEpoch() {
        epoch = new Object();
        currentProbes = successes = 0;
    }

    record Permit(Object epoch, boolean probe) {
    }
}
