package com.yakim.middleware.resilio.core;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一个已准入调用的占用，完成/关闭至多释放一次。
 * 仅在真实业务执行结束时完成；逻辑超时、interrupt 或 Future.cancel 不证明任务已停止。
 * 同步调用可用 try-with-resources；异步调用必须绑定真实终止生命周期。
 */
public final class Lease implements AutoCloseable {
    private final ConcurrencyGate gate;
    private final AtomicReference<Outcome> outcome = new AtomicReference<>();

    Lease(ConcurrencyGate gate) {
        this.gate = gate;
    }

    public boolean complete(Outcome result) {
        Objects.requireNonNull(result, "result");
        if (!outcome.compareAndSet(null, result)) {
            return false;
        }
        gate.release();
        return true;
    }

    public Optional<Outcome> outcome() {
        return Optional.ofNullable(outcome.get());
    }

    @Override
    public void close() {
        complete(Outcome.UNKNOWN);
    }
}
