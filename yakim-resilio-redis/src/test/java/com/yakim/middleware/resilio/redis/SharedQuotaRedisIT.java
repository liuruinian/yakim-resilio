package com.yakim.middleware.resilio.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator.PublishOutcome;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 真实 Redis 验收：不使用内存替身。缺少 {@code RESILIO_TEST_REDIS_URI} 时直接失败，
 * 不允许静默跳过——跳过会让「已用真实 Redis 验证」变成空话。
 */
class SharedQuotaRedisIT {
    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final SharedQuotaKeys KEYS = new SharedQuotaKeys(SECRET);

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate template;
    private static ReactiveStringRedisTemplate reactiveTemplate;

    @BeforeAll
    static void connect() {
        String uri = System.getenv("RESILIO_TEST_REDIS_URI");
        if (uri == null || uri.isBlank()) {
            throw new IllegalStateException(
                    "缺少 RESILIO_TEST_REDIS_URI：本测试必须连真实 Redis，不允许用替身或跳过");
        }
        factory = fromUri(uri);
        factory.afterPropertiesSet();
        factory.start();
        template = new StringRedisTemplate(factory);
        reactiveTemplate = new ReactiveStringRedisTemplate(factory);
        assertEquals("PONG", template.execute((org.springframework.data.redis.core.RedisCallback<String>) c ->
                c.ping()), "Redis 未就绪");
    }

    @AfterAll
    static void disconnect() {
        if (factory != null) factory.destroy();
    }

    @Test
    void burstIsSharedThenThrottledWithServerSideWait() {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        assertEquals(PublishOutcome.APPLIED, guard.publish(ref, config(1, 5, 1_000_000, 3), -1));

        for (int i = 1; i <= 3; i++) {
            assertInstanceOf(QuotaDecision.Allowed.class, guard.decide(ref, "alice"), "第 " + i + " 次应放行");
        }
        QuotaDecision limited = guard.decide(ref, "alice");
        QuotaDecision.Limited rejected = assertInstanceOf(QuotaDecision.Limited.class, limited);
        assertTrue(rejected.retryAfterNanos() > 0, "第 4 次必须给出正的等待时间");
    }

    @Test
    void concurrencyNeverExceedsBurst() throws Exception {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        guard.publish(ref, config(1, 5, 1_000_000, 3), -1);

        ExecutorService pool = Executors.newFixedThreadPool(20);
        try {
            List<Callable<QuotaDecision>> tasks = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                tasks.add(() -> guard.decide(ref, "alice"));
            }
            List<Future<QuotaDecision>> results = pool.invokeAll(tasks);
            long allowed = 0;
            for (Future<QuotaDecision> result : results) {
                if (result.get() instanceof QuotaDecision.Allowed) allowed++;
            }
            assertEquals(3, allowed, "20 个并发请求只能有 burst 次被放行");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void subjectsAreIsolatedAndStateCarriesTtl() {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        guard.publish(ref, config(1, 5, 1_000_000, 1), -1);

        assertInstanceOf(QuotaDecision.Allowed.class, guard.decide(ref, "alice"));
        assertInstanceOf(QuotaDecision.Limited.class, guard.decide(ref, "alice"));
        assertInstanceOf(QuotaDecision.Allowed.class, guard.decide(ref, "bob"), "不同主体必须互相独立");

        Long ttl = template.getExpire(KEYS.stateKey(ref, "alice"));
        assertTrue(ttl != null && ttl > 0, "主体状态键必须带 TTL，实际 " + ttl);
    }

    @Test
    void refillHappensAfterOneStep() throws Exception {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        // 每秒 10 次、burst 1：步长 100ms。
        guard.publish(ref, config(1, 10, 1_000_000, 1), -1);
        assertInstanceOf(QuotaDecision.Allowed.class, guard.decide(ref, "alice"));
        assertInstanceOf(QuotaDecision.Limited.class, guard.decide(ref, "alice"));

        Thread.sleep(150);
        assertInstanceOf(QuotaDecision.Allowed.class, guard.decide(ref, "alice"), "过一个步长后应恢复一次");
    }

    @Test
    void projectionRejectsStaleAndConflictingEpochs() {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);

        assertEquals(PublishOutcome.APPLIED, guard.publish(ref, config(1, 5, 1_000_000, 3), -1));
        assertEquals(PublishOutcome.STALE, guard.publish(ref, config(1, 5, 1_000_000, 3), 0),
                "同 epoch 重放必须被判为过期写入");
        assertEquals(PublishOutcome.CONFLICT, guard.publish(ref, config(2, 5, 1_000_000, 3), 7),
                "期望 epoch 与现存不一致必须判为并发冲突");
        assertEquals(PublishOutcome.APPLIED, guard.publish(ref, config(2, 5, 1_000_000, 3), 1));
        assertEquals("2", template.opsForHash().get(KEYS.configKey(ref), "epoch"));
    }

    @Test
    void tighteningConfigKeepsTheDebtInsteadOfRefillingTheBurst() {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        guard.publish(ref, config(1, 5, 1_000_000, 3), -1);
        for (int i = 0; i < 3; i++) {
            assertInstanceOf(QuotaDecision.Allowed.class, guard.decide(ref, "alice"));
        }
        // 此时已欠到 now+600ms。收紧到每秒 10 次（步长 100ms、容忍 200ms），
        // 若状态被重置就会重新发满 3 次突发；保留 TAT 则应立即受限。
        guard.publish(ref, config(2, 10, 1_000_000, 3), 1);
        assertInstanceOf(QuotaDecision.Limited.class, guard.decide(ref, "alice"));
    }

    @Test
    void algorithmTagMismatchRequiresMigrationInsteadOfMixingState() {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        guard.publish(ref, config(1, 5, 1_000_000, 3), -1);
        assertInstanceOf(QuotaDecision.Allowed.class, guard.decide(ref, "alice"));

        guard.publish(ref, new SharedQuotaConfig(2, 5, 1_000_000, 3, "sliding"), 1);
        SharedQuotaUnavailableException failure = assertThrows(SharedQuotaUnavailableException.class,
                () -> new SharedQuotaEvaluator(KEYS, new RedisSharedQuotaStore(template)).decide(ref, "alice"));
        assertTrue(failure.getMessage().contains("ALGORITHM_MIGRATION_REQUIRED"));
        // 策略层会把它当「不可用」处理，而不是继续用旧状态算。
        assertInstanceOf(QuotaDecision.Rejected.class, guard.decide(ref, "alice"));
    }

    @Test
    void missingConfigIsHandledByTheDeclaredPolicy() {
        SharedQuotaRef ref = freshRef();
        var closed = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        assertEquals("SHARED_QUOTA_UNAVAILABLE",
                ((QuotaDecision.Rejected) closed.decide(ref, "alice")).reason());

        var open = blockingGuard(QuotaFailurePolicy.FAIL_OPEN, null);
        assertInstanceOf(QuotaDecision.Degraded.class, open.decide(ref, "alice"));
    }

    @Test
    void unreachableRedisDegradesByPolicyInsteadOfHanging() {
        // 指向一个必然拒绝连接的端口，验证故障策略而不是网络行为。
        LettuceConnectionFactory dead = deadFactory();
        try {
            var store = new RedisSharedQuotaStore(new StringRedisTemplate(dead));
            var evaluator = new SharedQuotaEvaluator(KEYS, store);
            SharedQuotaRef ref = freshRef();

            var closed = new SharedQuotaGuard(evaluator,
                    new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.FAIL_CLOSED, null));
            assertInstanceOf(QuotaDecision.Rejected.class, closed.decide(ref, "alice"));

            var fallback = new SharedQuotaGuard(evaluator, new SharedQuotaFailureHandler(KEYS,
                    QuotaFailurePolicy.LOCAL_FALLBACK, r -> new com.yakim.middleware.resilio.core.RateLimit(
                            1, Duration.ofSeconds(1), 1)));
            QuotaDecision first = fallback.decide(ref, "alice");
            assertInstanceOf(QuotaDecision.Degraded.class, first);
            assertInstanceOf(QuotaDecision.Limited.class, fallback.decide(ref, "alice"));
        } finally {
            dead.destroy();
        }
    }

    /**
     * 真实故障下的可观测性：权威连接被拒（非 mock）时，降级放行必须发出事件，
     * 拒绝与保底限流不发。这是「降级静默失控」问题的端到端证据。
     */
    @Test
    void unreachableRedisFiresDegradedEventsOnlyOnDegradedAdmission() {
        LettuceConnectionFactory dead = deadFactory();
        try {
            var evaluator = new SharedQuotaEvaluator(KEYS, new RedisSharedQuotaStore(new StringRedisTemplate(dead)));
            SharedQuotaRef ref = freshRef();
            List<String> fired = java.util.Collections.synchronizedList(new ArrayList<>());
            com.yakim.middleware.resilio.adapter.quota.SharedQuotaEvents events =
                    (r, policy) -> fired.add(policy.name());

            var open = new RuleBasedSharedQuotaGate(evaluator, KEYS, null, events);
            var ruleOpen = new com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule(
                    ref, QuotaFailurePolicy.FAIL_OPEN);
            assertInstanceOf(QuotaDecision.Degraded.class, open.decide(ruleOpen, "alice"));
            assertEquals(List.of("FAIL_OPEN"), fired);

            // FAIL_CLOSED 拒绝：响应里有 503 信号，不发事件。
            var closedGate = new RuleBasedSharedQuotaGate(evaluator, KEYS, null, events);
            var ruleClosed = new com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule(
                    ref, QuotaFailurePolicy.FAIL_CLOSED);
            assertInstanceOf(QuotaDecision.Rejected.class, closedGate.decide(ruleClosed, "alice"));
            assertEquals(1, fired.size(), "FAIL_CLOSED 拒绝不能发降级事件");

            // LOCAL_FALLBACK：第一次降级放行发事件，第二次保底额度用尽变 LIMITED 不发。
            var fallbackGate = new RuleBasedSharedQuotaGate(evaluator, KEYS,
                    r -> new com.yakim.middleware.resilio.core.RateLimit(1, Duration.ofSeconds(1), 1), events);
            var ruleFallback = new com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule(
                    ref, QuotaFailurePolicy.LOCAL_FALLBACK);
            assertInstanceOf(QuotaDecision.Degraded.class, fallbackGate.decide(ruleFallback, "alice"));
            assertInstanceOf(QuotaDecision.Limited.class, fallbackGate.decide(ruleFallback, "alice"));
            assertEquals(List.of("FAIL_OPEN", "LOCAL_FALLBACK"), fired);
        } finally {
            dead.destroy();
        }
    }

    private static LettuceConnectionFactory deadFactory() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", 6399),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(300)).build());
        dead.afterPropertiesSet();
        dead.start();
        return dead;
    }

    /**
     * 脚本复用：Spring Data 首次 EVAL 后通过 EVALSHA 复用已加载脚本，
     * 失败时才回退 EVAL（NOSCRIPT）。这里用 commandstats 证明复用真的发生。
     */
    @Test
    void luaScriptIsReusedThroughEvalsha() {
        SharedQuotaRef ref = freshRef();
        var guard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        guard.publish(ref, config(1, 5, 1_000_000, 3), -1);
        guard.decide(ref, "alice");

        Object raw = template.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                c.execute("INFO",
                        "commandstats".getBytes(StandardCharsets.UTF_8)));
        String stats = raw instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8) : String.valueOf(raw);
        assertTrue(stats.contains("cmdstat_evalsha"),
                "Spring Data 应通过 EVALSHA 复用已加载脚本，实际 commandstats=" + stats);
    }

    @Test
    void reactivePathSharesTheSameSemantics() {
        SharedQuotaRef ref = freshRef();
        var syncGuard = blockingGuard(QuotaFailurePolicy.FAIL_CLOSED, null);
        syncGuard.publish(ref, config(1, 5, 1_000_000, 2), -1);

        var reactiveGuard = new ReactiveSharedQuotaGuard(KEYS, new ReactiveSharedQuotaStore(reactiveTemplate),
                new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.FAIL_CLOSED, null));

        assertEquals(new QuotaDecision.Allowed(1), reactiveGuard.decide(ref, "alice").block());
        assertEquals(new QuotaDecision.Allowed(1), reactiveGuard.decide(ref, "alice").block());
        assertInstanceOf(QuotaDecision.Limited.class, reactiveGuard.decide(ref, "alice").block());
    }

    @Test
    void reactiveProjectionUsesTheSameEpochGuard() {
        SharedQuotaRef ref = freshRef();
        var reactiveGuard = new ReactiveSharedQuotaGuard(KEYS, new ReactiveSharedQuotaStore(reactiveTemplate),
                new SharedQuotaFailureHandler(KEYS, QuotaFailurePolicy.FAIL_CLOSED, null));
        assertEquals(1L, reactiveGuard.publish(ref, config(1, 5, 1_000_000, 3), -1).block());
        assertEquals(-1L, reactiveGuard.publish(ref, config(1, 5, 1_000_000, 3), 0).block());
        assertEquals(-2L, reactiveGuard.publish(ref, config(3, 5, 1_000_000, 3), 2).block());
    }

    @Test
    void reactiveGateDispatchesByTheRuleOwnPolicy() {
        // 同一个 ref、同样的「无配置」故障，两种策略必须给出不同结论。
        // 如果实现里写死了一种策略，这里立刻会红。
        SharedQuotaRef ref = freshRef();
        var gate = new RuleBasedReactiveSharedQuotaGate(KEYS, new ReactiveSharedQuotaStore(reactiveTemplate), null);

        QuotaDecision closed = gate.decide(new com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule(
                ref, QuotaFailurePolicy.FAIL_CLOSED), "alice").block();
        assertEquals("SHARED_QUOTA_UNAVAILABLE", ((QuotaDecision.Rejected) closed).reason());

        QuotaDecision fallback = gate.decide(new com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule(
                ref, QuotaFailurePolicy.LOCAL_FALLBACK), "alice").block();
        assertEquals("LOCAL_FALLBACK_NOT_CONFIGURED", ((QuotaDecision.Rejected) fallback).reason(),
                "LOCAL_FALLBACK 缺保底速率时必须拒绝，不能静默放量");
    }

    @Test
    void reactiveGateEnforcesBurstAgainstRealLua() {
        SharedQuotaRef ref = freshRef();
        var evaluator = new SharedQuotaEvaluator(KEYS, new RedisSharedQuotaStore(template));
        assertEquals(PublishOutcome.APPLIED, evaluator.publish(ref, config(1, 5, 1_000_000, 2), -1));

        var gate = new RuleBasedReactiveSharedQuotaGate(KEYS, new ReactiveSharedQuotaStore(reactiveTemplate), null);
        var rule = new com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule(ref, QuotaFailurePolicy.FAIL_CLOSED);

        assertEquals(new QuotaDecision.Allowed(1), gate.decide(rule, "alice").block());
        assertEquals(new QuotaDecision.Allowed(1), gate.decide(rule, "alice").block());
        assertInstanceOf(QuotaDecision.Limited.class, gate.decide(rule, "alice").block(),
                "响应式路径必须与阻塞路径共享同一份 Lua 语义");
    }

    private static SharedQuotaGuard blockingGuard(QuotaFailurePolicy policy,
                                                  java.util.function.Function<SharedQuotaRef,
                                                          com.yakim.middleware.resilio.core.RateLimit> rates) {
        return new SharedQuotaGuard(new SharedQuotaEvaluator(KEYS, new RedisSharedQuotaStore(template)),
                new SharedQuotaFailureHandler(KEYS, policy, rates));
    }

    private static SharedQuotaConfig config(long epoch, long permits, long periodMicros, int burst) {
        return new SharedQuotaConfig(epoch, permits, periodMicros, burst, "gcra");
    }

    private static SharedQuotaRef freshRef() {
        return new SharedQuotaRef("it", "shared", "q" + UUID.randomUUID().toString().substring(0, 8));
    }

    /** 本版本没有接受 URI 字符串的连接工厂构造器，这里显式拆解 host/port/库号。 */
    private static LettuceConnectionFactory fromUri(String uri) {
        URI parsed = URI.create(uri);
        RedisStandaloneConfiguration standalone =
                new RedisStandaloneConfiguration(parsed.getHost(), parsed.getPort());
        String path = parsed.getPath();
        if (path != null && path.length() > 1) {
            standalone.setDatabase(Integer.parseInt(path.substring(1)));
        }
        return new LettuceConnectionFactory(standalone,
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).build());
    }
}
