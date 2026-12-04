package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.controlplane.app.SharedQuotaService;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalState;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.ReleaseApprovalGate;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSpec;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaStore;
import com.yakim.middleware.resilio.controlplane.infrastructure.ApprovalMapper;
import com.yakim.middleware.resilio.controlplane.infrastructure.JdbcReleaseApprovalGate;
import com.yakim.middleware.resilio.controlplane.infrastructure.SecurityAuditMapper;
import com.yakim.middleware.resilio.controlplane.infrastructure.SharedQuotaJdbcStore;
import com.yakim.middleware.resilio.controlplane.infrastructure.SharedQuotaMapper;
import com.yakim.middleware.resilio.controlplane.infrastructure.SharedQuotaRedisSink;
import com.yakim.middleware.resilio.redis.RedisSharedQuotaStore;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator;
import com.yakim.middleware.resilio.redis.SharedQuotaKeys;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 真实 PostgreSQL + 真实 Redis 的共享配额验收。
 * <p>
 * 存在的理由：{@code SharedQuotaMapper} 的 SQL（UPSERT 内递增 epoch、{@code RETURNING}、
 * 部分索引、{@code WHERE projected_epoch < epoch} 条件更新）用假 store 根本测不到，
 * 而这些正是「看起来写完了、一跑就错」的地方。
 * <p>
 * 缺环境变量时直接失败，不静默跳过。
 */
class SharedQuotaPostgresIT {
    private static final String URL = required("RESILIO_TEST_DB_URL");
    private static final String USER = required("RESILIO_TEST_DB_USERNAME");
    private static final String PASSWORD = required("RESILIO_TEST_DB_PASSWORD");
    private static final String REDIS_URI = required("RESILIO_TEST_REDIS_URI");
    private static final String SECRET = required("RESILIO_TEST_SUBJECT_SECRET");

    private static final String RUN = UUID.randomUUID().toString().substring(0, 8);
    private static SqlSessionFactory factory;
    private static StringRedisTemplate redis;
    private static LettuceConnectionFactory redisFactory;

    @BeforeAll
    static void prepare() throws Exception {
        applyDdlIfAbsent("V2__shared_quota.sql", "resilio.shared_quota");
        applyDdlIfAbsent("V3__security_audit.sql", "resilio.security_audit");
        applyDdlIfAbsent("V4__approval.sql", "resilio.approval");
        UnpooledDataSource dataSource =
                new UnpooledDataSource("org.postgresql.Driver", URL, USER, PASSWORD);
        Configuration configuration = new Configuration(
                new Environment("it", new JdbcTransactionFactory(), dataSource));
        configuration.addMapper(SharedQuotaMapper.class);
        configuration.addMapper(SecurityAuditMapper.class);
        configuration.addMapper(ApprovalMapper.class);
        factory = new SqlSessionFactoryBuilder().build(configuration);

        redisFactory = fromUri(REDIS_URI);
        redisFactory.afterPropertiesSet();
        redisFactory.start();
        redis = new StringRedisTemplate(redisFactory);
        assertEquals("PONG", redis.execute(
                (org.springframework.data.redis.connection.RedisConnection connection) -> connection.ping()));
    }

    @AfterAll
    static void cleanUp() throws Exception {
        try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM resilio.shared_quota WHERE environment = 'it-" + RUN + "'");
            statement.executeUpdate("DELETE FROM resilio.security_audit WHERE actor LIKE 'it-" + RUN + "%'");
            statement.executeUpdate("DELETE FROM resilio.approval WHERE requester LIKE 'it-" + RUN + "%'");
        }
        if (redisFactory != null) redisFactory.destroy();
    }

    @Test
    void ddlCreatesTableAndPartialIndex() throws Exception {
        try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            assertTrue(exists(statement, "SELECT to_regclass('resilio.shared_quota') IS NOT NULL"),
                    "迁移脚本必须真正建出表");
            assertTrue(exists(statement,
                            "SELECT EXISTS (SELECT 1 FROM pg_indexes WHERE schemaname='resilio' "
                                    + "AND indexname='shared_quota_pending')"),
                    "待投影部分索引必须存在");
            // 部分索引只覆盖落后行：让 planner 用到它需要谓词与索引定义一致。
            assertTrue(exists(statement,
                            "SELECT pg_get_expr(indpred, indrelid) LIKE '%projected_epoch%' "
                                    + "FROM pg_index WHERE indexrelid = 'resilio.shared_quota_pending'::regclass"),
                    "索引谓词必须基于 projected_epoch");
        }
    }

    @Test
    void publishKeepsEpochStrictlyIncreasingPerQuota() {
        SharedQuotaRef ref = newRef("monotonic");
        try (SqlSession session = factory.openSession(true)) {
            SharedQuotaStore store = new SharedQuotaJdbcStore(session.getMapper(SharedQuotaMapper.class));
            assertEquals(1L, store.publish(spec(ref, 5)));
            assertEquals(2L, store.publish(spec(ref, 6)), "同一配额再次发布必须拿到更大的 epoch");
            assertEquals(3L, store.publish(spec(ref, 7)));
            assertEquals(1L, store.publish(spec(newRef("other"), 5)), "不同配额各自从 1 开始");
        }
    }

    @Test
    void bulkPublishPersistsLatestParametersWithTheHighestEpoch() {
        SharedQuotaRef ref = newRef("latest");
        try (SqlSession session = factory.openSession(true)) {
            SharedQuotaStore store = new SharedQuotaJdbcStore(session.getMapper(SharedQuotaMapper.class));
            for (int i = 1; i <= 3; i++) store.publish(spec(ref, i * 10L));

            SharedQuotaStore.Pending row = store.find(ref).orElseThrow();
            assertEquals(3L, row.epoch());
            assertEquals(30L, row.spec().permits(), "参数必须是最新一次发布的值，而不是首次的值");
            assertEquals(0L, row.projectedEpoch(), "尚未投影");
        }
    }

    @Test
    void pendingOnlyReturnsRowsBehindAndAdvanceIsMonotonic() {
        SharedQuotaRef ref = newRef("pending");
        try (SqlSession session = factory.openSession(true)) {
            SharedQuotaStore store = new SharedQuotaJdbcStore(session.getMapper(SharedQuotaMapper.class));
            store.publish(spec(ref, 5));
            store.publish(spec(ref, 6));

            SharedQuotaStore.Pending row = pendingFor(store, ref);
            assertEquals(2L, row.epoch());
            assertEquals(0L, row.projectedEpoch());

            assertTrue(store.markProjected(row.id(), 2L));
            assertEquals(2L, store.find(ref).orElseThrow().projectedEpoch());
            assertFalse(pendingContains(store, ref), "投影完成后不应再出现在待投影列表里");
            assertFalse(store.markProjected(row.id(), 2L), "重复推进必须是无操作，不能把进度写回退");
        }
    }

    @Test
    void failureReasonIsRecordedWithoutAdvancingProgress() {
        SharedQuotaRef ref = newRef("reason");
        try (SqlSession session = factory.openSession(true)) {
            SharedQuotaStore store = new SharedQuotaJdbcStore(session.getMapper(SharedQuotaMapper.class));
            store.publish(spec(ref, 5));
            SharedQuotaStore.Pending row = pendingFor(store, ref);

            store.markReason(row.id(), "UNAVAILABLE");
            assertEquals(0L, store.find(ref).orElseThrow().projectedEpoch(), "失败不得推进进度");
            assertTrue(pendingContains(store, ref), "失败后必须仍然待投影，下一轮重试");
        }
    }

    @Test
    void concurrentPublishesNeverShareAnEpoch() throws Exception {
        SharedQuotaRef ref = newRef("race");
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Long>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    // 每个线程独立 session：SqlSession 不是线程安全的。
                    try (SqlSession session = factory.openSession(true)) {
                        return new SharedQuotaJdbcStore(session.getMapper(SharedQuotaMapper.class)).publish(spec(ref, 5));
                    }
                });
            }
            Set<Long> epochs = new HashSet<>();
            for (Future<Long> future : pool.invokeAll(tasks)) {
                assertTrue(epochs.add(future.get()), "并发发布拿到了重复 epoch");
            }
            assertEquals(threads, epochs.size());
            assertEquals((long) threads, epochs.stream().mapToLong(Long::longValue).max().orElseThrow());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void publishThenProjectEndsUpEnforcedByTheLuaScript() {
        SharedQuotaRef ref = newRef("e2e");
        SharedQuotaKeys keys = new SharedQuotaKeys(Base64.getDecoder().decode(SECRET));
        SharedQuotaEvaluator evaluator = new SharedQuotaEvaluator(keys, new RedisSharedQuotaStore(redis));

        long epoch;
        try (SqlSession session = factory.openSession(true)) {
            SharedQuotaStore store = new SharedQuotaJdbcStore(session.getMapper(SharedQuotaMapper.class));
            SharedQuotaService service = new SharedQuotaService(store, new SharedQuotaRedisSink(evaluator));

            epoch = (Long) service.publish(new SharedQuotaSpec(ref, 5, 1_000_000, 2, "gcra")).get("epoch");
            assertTrue((Integer) service.project(50).get("applied") >= 1, "投影必须至少成功推进一行");
            assertEquals(epoch, store.find(ref).orElseThrow().projectedEpoch(), "投影进度必须等于目标版本");
        }

        // 真正走一遍 Lua：burst=2 时只允许两次，其余必须被拒。
        assertEquals(new QuotaDecision.Allowed(epoch), evaluator.decide(ref, "subject-a"));
        assertInstanceOf(QuotaDecision.Allowed.class, evaluator.decide(ref, "subject-a"));
        assertInstanceOf(QuotaDecision.Limited.class, evaluator.decide(ref, "subject-a"));
        assertInstanceOf(QuotaDecision.Allowed.class, evaluator.decide(ref, "subject-b"),
                "不同主体互不影响");
    }

    @Test
    void reprojectionIsIdempotentAndReportsStale() throws Exception {
        SharedQuotaRef ref = newRef("idempotent");
        SharedQuotaKeys keys = new SharedQuotaKeys(Base64.getDecoder().decode(SECRET));
        SharedQuotaEvaluator evaluator = new SharedQuotaEvaluator(keys, new RedisSharedQuotaStore(redis));

        try (SqlSession session = factory.openSession(true)) {
            SharedQuotaStore store = new SharedQuotaJdbcStore(session.getMapper(SharedQuotaMapper.class));
            SharedQuotaService service = new SharedQuotaService(store, new SharedQuotaRedisSink(evaluator));
            service.publish(new SharedQuotaSpec(ref, 5, 1_000_000, 2, "gcra"));
            assertTrue((Integer) service.project(50).get("applied") >= 1);

            // 人为把进度退回，再次投影应当拿到 STALE 而不是报错或重复计数。
            SharedQuotaStore.Pending row = store.find(ref).orElseThrow();
            try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE resilio.shared_quota SET projected_epoch = 0 WHERE id = '"
                        + row.id() + "'");
            }
            assertTrue((Integer) service.project(50).get("stale") >= 1, "Redis 已是最新版本时必须判为 STALE");
            assertEquals(row.epoch(), store.find(ref).orElseThrow().projectedEpoch());
        }
    }

    @Test
    void securityAuditPersistsGrantedAndDeniedRowsWithReason() throws Exception {
        String grantor = "it-" + RUN + "-user";
        String rejected = "it-" + RUN + "-anon";
        try (SqlSession session = factory.openSession(true)) {
            SecurityAuditMapper mapper = session.getMapper(SecurityAuditMapper.class);
            mapper.record(grantor, "quota:write", "GRANTED", "");
            mapper.record(rejected, "quota:write", "DENIED", "ROLE_REQUIRED");
        }

        try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
             java.sql.PreparedStatement statement = connection.prepareStatement(
                     "SELECT actor, result, reason, created_at IS NOT NULL AS has_time "
                             + "FROM resilio.security_audit WHERE actor IN (?, ?) ORDER BY id")) {
            statement.setString(1, grantor);
            statement.setString(2, rejected);
            try (ResultSet rows = statement.executeQuery()) {
                assertTrue(rows.next(), "通过的记录必须落库");
                assertEquals("GRANTED", rows.getString("result"));
                assertEquals("", rows.getString("reason"));
                assertTrue(rows.getBoolean("has_time"), "created_at 必须有默认值");

                assertTrue(rows.next(), "被拒的记录也必须落库");
                assertEquals("DENIED", rows.getString("result"));
                assertEquals("ROLE_REQUIRED", rows.getString("reason"), "原因码必须保留，否则无法排查暴力尝试");
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void auditResultIsConstrainedByTheDatabaseNotJustByJava() throws Exception {
        // 校验约束是否真的建了：如果只在 Java 里枚举，一条手工 SQL 就能写进非法状态。
        try (SqlSession session = factory.openSession(true)) {
            SecurityAuditMapper mapper = session.getMapper(SecurityAuditMapper.class);
            assertThrows(org.apache.ibatis.exceptions.PersistenceException.class,
                    () -> mapper.record("it-" + RUN + "-bad", "quota:write", "MAYBE", ""));
        }
    }

    @Test
    void auditTableDeclaresItsIndexes() throws Exception {
        try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            assertTrue(exists(statement, "SELECT to_regclass('resilio.security_audit') IS NOT NULL"));
            assertTrue(exists(statement, "SELECT EXISTS (SELECT 1 FROM pg_indexes "
                    + "WHERE schemaname='resilio' AND indexname='security_audit_actor')"),
                    "排查「某主体连续被拒」依赖 actor 索引");
        }
    }

    @Test
    void approvalConditionalUpdateIsTheConcurrencyGuard() throws Exception {
        UUID id = UUID.randomUUID();
        String requester = "it-" + RUN + "-req";
        String approver = "it-" + RUN + "-approver";
        try (SqlSession session = factory.openSession(true)) {
            ApprovalMapper mapper = session.getMapper(ApprovalMapper.class);
            assertEquals(1, mapper.insert(id, "release:create", "app-" + RUN, "a".repeat(64),
                    "例行发布", requester, Instant.now().plusSeconds(3600)));

            assertEquals(1, mapper.decide(id, ApprovalState.APPROVED, approver, "同意", false, Instant.now()));
            assertEquals(0, mapper.decide(id, ApprovalState.REJECTED, approver, "反悔", false, Instant.now()),
                    "终态不可再变：第二个审批人必须拿不到行");

            Map<String, Object> row = mapper.find(id);
            assertNotNull(row);
            assertEquals("APPROVED", row.get("state").toString());
            assertNotNull(row.get("decided_at"), "决策时间必须写入");
            assertEquals(Boolean.FALSE, row.get("self_approved"));
        }
    }

    @Test
    void approvedHashesOnlyMatchesApprovedRowsWithTheSameContent() throws Exception {
        String requester = "it-" + RUN + "-req2";
        String target = "app-" + RUN + "-2";
        UUID approved = UUID.randomUUID();
        UUID pending = UUID.randomUUID();
        try (SqlSession session = factory.openSession(true)) {
            ApprovalMapper mapper = session.getMapper(ApprovalMapper.class);
            mapper.insert(approved, "release:create", target, "c".repeat(64), "发布 A", requester,
                    Instant.now().plusSeconds(3600));
            mapper.insert(pending, "release:create", target, "d".repeat(64), "发布 B", requester,
                    Instant.now().plusSeconds(3600));
            mapper.decide(approved, ApprovalState.APPROVED, "it-" + RUN + "-approver", "同意", false, Instant.now());

            assertEquals(1, mapper.approvedHashes("release:create", target, "c".repeat(64)).size(),
                    "已批准且内容一致才算命中");
            assertTrue(mapper.approvedHashes("release:create", target, "d".repeat(64)).isEmpty(),
                    "仍为 PENDING 的审批不能当作已批准");
            assertTrue(mapper.approvedHashes("release:create", target, "e".repeat(64)).isEmpty(),
                    "内容摘要不符就不能放行");
        }
    }

    @Test
    void releaseGateRequiresAnApprovedApprovalForThatExactContent() throws Exception {
        String target = "app-" + RUN + "-gate";
        String approvedHash = "1".repeat(64);
        String otherHash = "2".repeat(64);
        try (SqlSession session = factory.openSession(true)) {
            ApprovalMapper mapper = session.getMapper(ApprovalMapper.class);
            ReleaseApprovalGate gate = new JdbcReleaseApprovalGate(mapper);

            // 1) 没有任何审批：必须拒绝，而且原因码要能区分「缺审批」与「没权限」。
            CommandRejected missing = assertThrows(CommandRejected.class,
                    () -> gate.requireApproved("release:create", target, approvedHash));
            assertEquals(CommandRejected.Kind.FORBIDDEN, missing.kind());
            assertEquals("APPROVAL_REQUIRED", missing.getMessage());

            // 2) 批准了 H1，但想发 H2：内容不符必须拒——这才是「审批的是内容」的意义。
            UUID id = UUID.randomUUID();
            mapper.insert(id, "release:create", target, approvedHash, "发布 H1", "it-" + RUN + "-gate-req",
                    Instant.now().plusSeconds(3600));
            mapper.decide(id, ApprovalState.APPROVED, "it-" + RUN + "-approver", "同意", false, Instant.now());

            gate.requireApproved("release:create", target, approvedHash);   // 不抛就通过
            CommandRejected changed = assertThrows(CommandRejected.class,
                    () -> gate.requireApproved("release:create", target, otherHash));
            assertEquals("APPROVAL_REQUIRED", changed.getMessage());
        }
    }

    @Test
    void pendingApprovalIsNotEnoughToPublish() throws Exception {
        String target = "app-" + RUN + "-pending";
        String hash = "3".repeat(64);
        try (SqlSession session = factory.openSession(true)) {
            ApprovalMapper mapper = session.getMapper(ApprovalMapper.class);
            mapper.insert(UUID.randomUUID(), "release:create", target, hash, "待审批",
                    "it-" + RUN + "-pending-req", Instant.now().plusSeconds(3600));

            ReleaseApprovalGate gate = new JdbcReleaseApprovalGate(mapper);
            CommandRejected rejected = assertThrows(CommandRejected.class,
                    () -> gate.requireApproved("release:create", target, hash));
            assertEquals("APPROVAL_REQUIRED", rejected.getMessage(),
                    "提交了不算批准，只有 APPROVED 才能放行");
        }
    }

    @Test
    void gateRefusesToDecideWithoutAContentHash() throws Exception {
        try (SqlSession session = factory.openSession(true)) {
            ReleaseApprovalGate gate = new JdbcReleaseApprovalGate(session.getMapper(ApprovalMapper.class));
            // 无法证明「批的是什么」时不能放行。
            CommandRejected rejected = assertThrows(CommandRejected.class,
                    () -> gate.requireApproved("release:create", "app-" + RUN, " "));
            assertEquals(CommandRejected.Kind.INVALID, rejected.kind());
            assertEquals("APPROVAL_HASH_REQUIRED", rejected.getMessage());
        }
    }

    @Test
    void auditExportQueryHonoursWindowAndLimit() throws Exception {
        String actor = "it-" + RUN + "-export";
        Instant now = Instant.now();
        try (SqlSession session = factory.openSession(true)) {
            SecurityAuditMapper mapper = session.getMapper(SecurityAuditMapper.class);
            mapper.record(actor, "a1", "GRANTED", "");
            mapper.record(actor, "a2", "DENIED", "ROLE_REQUIRED");
            mapper.record(actor, "a3", "GRANTED", "");

            // 1) 窗口覆盖当前时间时必须能看到本 run 的行。
            List<Map<String, Object>> recent = mapper.exportSince(now.minusSeconds(600), now.plusSeconds(600), 100);
            assertTrue(recent.stream().anyMatch(row -> actor.equals(row.get("actor"))),
                    "导出窗口必须包含刚写入的审计行");

            // 2) 时间倒序：最新一条在最前（同一秒内靠 id/插入顺序不可依赖，只验集合成员）。
            assertNotNull(recent.get(0).get("created_at"), "created_at 必须能读回");

            // 3) LIMIT 必须生效：否则大表导出会把内存抬到 OOM。
            assertEquals(1, mapper.exportSince(now.minusSeconds(600), now.plusSeconds(600), 1).size());

            // 4) 完全落在过去的窗口不得混入当前数据。
            List<Map<String, Object>> older = mapper.exportSince(now.minusSeconds(7200), now.minusSeconds(3600), 100);
            assertTrue(older.stream().noneMatch(row -> actor.equals(row.get("actor"))),
                    "时间窗口之外的审计行不能出现在结果里");
        }
    }

    private static SharedQuotaRef newRef(String label) {
        return new SharedQuotaRef("it-" + RUN, "qa", label + "-" + UUID.randomUUID().toString().substring(0, 6));
    }

    private static SharedQuotaSpec spec(SharedQuotaRef ref, long permits) {
        return new SharedQuotaSpec(ref, permits, 1_000_000, 3, "gcra");
    }

    private static SharedQuotaStore.Pending pendingFor(SharedQuotaStore store, SharedQuotaRef ref) {
        for (SharedQuotaStore.Pending row : store.pending(200)) {
            if (row.spec().ref().equals(ref)) return row;
        }
        throw new AssertionError("待投影列表中找不到 " + ref.displayName());
    }

    private static boolean pendingContains(SharedQuotaStore store, SharedQuotaRef ref) {
        return store.pending(200).stream().anyMatch(row -> row.spec().ref().equals(ref));
    }

    private static boolean exists(Statement statement, String sql) throws Exception {
        try (ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next(), "查询必须返回一行: " + sql);
            return result.getBoolean(1);
        }
    }

    /**
     * 直接把迁移文本执行一遍，验证 DDL 在真实 PG 上可执行。
     * 刻意不走 Flyway：本地库的迁移历史由既有 Job 维护，这里不该改动它。
     */
    private static void applyDdlIfAbsent(String migration, String table) throws Exception {
        try (Connection connection = DriverManager.getConnection(URL, USER, PASSWORD);
             Statement statement = connection.createStatement()) {
            if (exists(statement, "SELECT to_regclass('" + table + "') IS NOT NULL")) return;
            for (String sql : migrationStatements(migration)) {
                statement.execute(sql);
            }
        }
    }

    private static List<String> migrationStatements(String migration) throws IOException {
        try (InputStream in = SharedQuotaPostgresIT.class.getResourceAsStream("/db/migration/" + migration)) {
            assertNotNull(in, "找不到迁移脚本 " + migration);
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            List<String> statements = new ArrayList<>();
            for (String chunk : text.split(";")) {
                String sql = stripComments(chunk).trim();
                if (!sql.isEmpty()) statements.add(sql);
            }
            return statements;
        }
    }

    private static String stripComments(String chunk) {
        StringBuilder kept = new StringBuilder();
        for (String line : chunk.split("\n")) {
            if (!line.trim().startsWith("--")) kept.append(line).append('\n');
        }
        return kept.toString();
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少 " + name + "：本测试必须连真实 PG/Redis，不允许跳过");
        }
        return value;
    }

    private static LettuceConnectionFactory fromUri(String uri) {
        URI parsed = URI.create(uri);
        RedisStandaloneConfiguration standalone =
                new RedisStandaloneConfiguration(parsed.getHost(), parsed.getPort());
        return new LettuceConnectionFactory(standalone,
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).build());
    }
}
