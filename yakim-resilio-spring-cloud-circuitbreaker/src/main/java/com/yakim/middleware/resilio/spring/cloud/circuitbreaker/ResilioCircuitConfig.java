package com.yakim.middleware.resilio.spring.cloud.circuitbreaker;

import com.yakim.middleware.resilio.core.CircuitPolicy;
import java.time.Duration;
import java.util.Objects;
import org.springframework.cloud.client.circuitbreaker.ConfigBuilder;

/**
 * Spring Cloud 侧的熔断配置，语义与 Resilience4j 常用字段对齐，但独立实现、不依赖其代码。
 * 比例使用百分比（0~100），转换到内核基点时向上取整并夹到 1~10000，避免 0 被误当作“禁用”。
 */
public final class ResilioCircuitConfig {
    private final CircuitPolicy.WindowType windowType;
    private final int slidingWindowSize;
    private final Duration bucketDuration;
    private final int minimumNumberOfCalls;
    private final int failureRateBps;
    private final int slowCallRateBps;
    private final Duration slowCallDurationThreshold;
    private final Duration waitDurationInOpenState;
    private final Duration waitDurationInOpenStateJitter;
    private final int permittedNumberOfCallsInHalfOpenState;
    private final Duration maxWaitDurationInHalfOpenState;

    private ResilioCircuitConfig(Builder builder) {
        this.windowType = builder.windowType;
        this.slidingWindowSize = builder.slidingWindowSize;
        this.bucketDuration = builder.bucketDuration;
        this.minimumNumberOfCalls = builder.minimumNumberOfCalls;
        this.failureRateBps = percentToBps(builder.failureRateThreshold, "failureRateThreshold");
        this.slowCallRateBps = percentToBps(builder.slowCallRateThreshold, "slowCallRateThreshold");
        this.slowCallDurationThreshold = builder.slowCallDurationThreshold;
        this.waitDurationInOpenState = builder.waitDurationInOpenState;
        this.waitDurationInOpenStateJitter = builder.waitDurationInOpenStateJitter;
        this.permittedNumberOfCallsInHalfOpenState = builder.permittedNumberOfCallsInHalfOpenState;
        this.maxWaitDurationInHalfOpenState = builder.maxWaitDurationInHalfOpenState;
    }

    public static Builder builder() { return new Builder(); }

    /** 以给定配置为起点继续修改，供 configure 使用。 */
    public static Builder builder(ResilioCircuitConfig source) { return new Builder(source); }

    /** 转换为内核实策略；参数非法时在创建阶段就失败，不进入半可用状态。 */
    CircuitPolicy toPolicy(String id) {
        try {
            return new CircuitPolicy(windowType, slidingWindowSize, bucketDuration, minimumNumberOfCalls,
                    failureRateBps, slowCallRateBps, slowCallDurationThreshold, waitDurationInOpenState,
                    waitDurationInOpenStateJitter, permittedNumberOfCallsInHalfOpenState, maxWaitDurationInHalfOpenState);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("熔断配置非法, id=" + id + ": " + invalid.getMessage(), invalid);
        }
    }

    static int percentToBps(float percent, String field) {
        if (!Float.isFinite(percent) || percent <= 0 || percent > 100) {
            throw new IllegalArgumentException(field + " 必须在 (0,100] 之间");
        }
        long bps = Math.round((double) percent * 100);
        return (int) Math.max(1, Math.min(10_000, bps));
    }

    public CircuitPolicy.WindowType windowType() { return windowType; }
    public int slidingWindowSize() { return slidingWindowSize; }
    public int minimumNumberOfCalls() { return minimumNumberOfCalls; }
    public int failureRateBps() { return failureRateBps; }
    public int slowCallRateBps() { return slowCallRateBps; }
    public Duration slowCallDurationThreshold() { return slowCallDurationThreshold; }
    public Duration waitDurationInOpenState() { return waitDurationInOpenState; }
    public int permittedNumberOfCallsInHalfOpenState() { return permittedNumberOfCallsInHalfOpenState; }
    public Duration maxWaitDurationInHalfOpenState() { return maxWaitDurationInHalfOpenState; }

    /** 与 Spring Cloud 的 configure 回调配合使用；每次 configure 都从当前默认值重新构建。 */
    public static final class Builder implements ConfigBuilder<ResilioCircuitConfig> {
        private CircuitPolicy.WindowType windowType = CircuitPolicy.WindowType.COUNT;
        private int slidingWindowSize = 100;
        private Duration bucketDuration = Duration.ZERO;
        private int minimumNumberOfCalls = 10;
        private float failureRateThreshold = 50f;
        private float slowCallRateThreshold = 100f;
        private Duration slowCallDurationThreshold = Duration.ofSeconds(60);
        private Duration waitDurationInOpenState = Duration.ofSeconds(60);
        private Duration waitDurationInOpenStateJitter = Duration.ZERO;
        private int permittedNumberOfCallsInHalfOpenState = 10;
        private Duration maxWaitDurationInHalfOpenState = Duration.ofMinutes(1);

        private Builder() { }

        private Builder(ResilioCircuitConfig source) {
            Objects.requireNonNull(source, "source");
            this.windowType = source.windowType;
            this.slidingWindowSize = source.slidingWindowSize;
            this.bucketDuration = source.bucketDuration;
            this.minimumNumberOfCalls = source.minimumNumberOfCalls;
            this.failureRateThreshold = source.failureRateBps / 100f;
            this.slowCallRateThreshold = source.slowCallRateBps / 100f;
            this.slowCallDurationThreshold = source.slowCallDurationThreshold;
            this.waitDurationInOpenState = source.waitDurationInOpenState;
            this.waitDurationInOpenStateJitter = source.waitDurationInOpenStateJitter;
            this.permittedNumberOfCallsInHalfOpenState = source.permittedNumberOfCallsInHalfOpenState;
            this.maxWaitDurationInHalfOpenState = source.maxWaitDurationInHalfOpenState;
        }

        public Builder setSlidingWindowType(CircuitPolicy.WindowType windowType) {
            this.windowType = Objects.requireNonNull(windowType, "windowType");
            return this;
        }

        public Builder setSlidingWindowSize(int slidingWindowSize) {
            this.slidingWindowSize = slidingWindowSize;
            return this;
        }

        /** TIME 窗口的桶宽度；COUNT 窗口必须为零。 */
        public Builder setBucketDuration(Duration bucketDuration) {
            this.bucketDuration = Objects.requireNonNull(bucketDuration, "bucketDuration");
            return this;
        }

        public Builder setMinimumNumberOfCalls(int minimumNumberOfCalls) {
            this.minimumNumberOfCalls = minimumNumberOfCalls;
            return this;
        }

        public Builder setFailureRateThreshold(float failureRateThreshold) {
            this.failureRateThreshold = failureRateThreshold;
            return this;
        }

        public Builder setSlowCallRateThreshold(float slowCallRateThreshold) {
            this.slowCallRateThreshold = slowCallRateThreshold;
            return this;
        }

        public Builder setSlowCallDurationThreshold(Duration slowCallDurationThreshold) {
            this.slowCallDurationThreshold = Objects.requireNonNull(slowCallDurationThreshold);
            return this;
        }

        public Builder setWaitDurationInOpenState(Duration waitDurationInOpenState) {
            this.waitDurationInOpenState = Objects.requireNonNull(waitDurationInOpenState);
            return this;
        }

        public Builder setWaitDurationInOpenStateJitter(Duration jitter) {
            this.waitDurationInOpenStateJitter = Objects.requireNonNull(jitter);
            return this;
        }

        public Builder setPermittedNumberOfCallsInHalfOpenState(int permitted) {
            this.permittedNumberOfCallsInHalfOpenState = permitted;
            return this;
        }

        /** 半开最长驻留；内核要求为正，不能表达 Resilience4j 的“0 表示不限”。 */
        public Builder setMaxWaitDurationInHalfOpenState(Duration maxWait) {
            this.maxWaitDurationInHalfOpenState = Objects.requireNonNull(maxWait);
            return this;
        }

        @Override public ResilioCircuitConfig build() { return new ResilioCircuitConfig(this); }
    }
}
