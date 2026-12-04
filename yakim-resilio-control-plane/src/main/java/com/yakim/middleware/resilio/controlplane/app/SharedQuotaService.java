package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSink;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSink.Result;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSpec;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaStore;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 共享配额的发布与投影编排。
 * <p>
 * 发布只写 PG（原子递增 epoch），投影才碰 Redis。两者分开的原因：
 * 发布必须短事务且可重放，而 Redis 可能不可用；把它们绑在一个请求里，
 * 就会出现「PG 已提交、Redis 写失败、调用方以为失败又重试」的半可用状态。
 */
public final class SharedQuotaService {
    private static final int MAX_BATCH = 200;

    private final SharedQuotaStore store;
    private final SharedQuotaSink sink;

    public SharedQuotaService(SharedQuotaStore store, SharedQuotaSink sink) {
        this.store = store;
        this.sink = sink;
    }

    /** 发布（或更新）一条配置，返回本次生效的 epoch。 */
    public Map<String, Object> publish(SharedQuotaSpec spec) {
        long epoch = store.publish(spec);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("environment", spec.ref().environment());
        result.put("domain", spec.ref().domain());
        result.put("quotaId", spec.ref().quotaId());
        result.put("epoch", epoch);
        result.put("projection", "PENDING");
        return result;
    }

    /**
     * 投影一批待生效配置。逐行独立结算：一行失败不影响其它行。
     * 只有 APPLIED 与 STALE 才推进进度——STALE 表示 Redis 已有不低的目标版本，属于幂等重放。
     */
    public Map<String, Object> project(int limit) {
        int size = Math.max(1, Math.min(limit, MAX_BATCH));
        int applied = 0;
        int stale = 0;
        int conflict = 0;
        int unavailable = 0;
        for (SharedQuotaStore.Pending row : store.pending(size)) {
            Result result = sink.apply(row.spec(), row.epoch(), row.projectedEpoch());
            switch (result) {
                case APPLIED -> {
                    if (store.markProjected(row.id(), row.epoch())) applied++;
                }
                case STALE -> {
                    if (store.markProjected(row.id(), row.epoch())) stale++;
                }
                case CONFLICT -> {
                    // 不推进：Redis 的版本比我们认知的更新，说明有人绕过控制面改过配置，需要人工确认。
                    store.markReason(row.id(), "CONFLICT");
                    conflict++;
                }
                case UNAVAILABLE -> {
                    store.markReason(row.id(), "UNAVAILABLE");
                    unavailable++;
                }
            }
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("applied", applied);
        summary.put("stale", stale);
        summary.put("conflict", conflict);
        summary.put("unavailable", unavailable);
        return summary;
    }

    public Object find(com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef ref) {
        return store.find(ref).map(row -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("quotaId", row.spec().ref().quotaId());
            view.put("environment", row.spec().ref().environment());
            view.put("domain", row.spec().ref().domain());
            view.put("permits", row.spec().permits());
            view.put("periodMicros", row.spec().periodMicros());
            view.put("burst", row.spec().burst());
            view.put("tag", row.spec().tag());
            view.put("epoch", row.epoch());
            view.put("projectedEpoch", row.projectedEpoch());
            return view;
        }).orElse(null);
    }
}
