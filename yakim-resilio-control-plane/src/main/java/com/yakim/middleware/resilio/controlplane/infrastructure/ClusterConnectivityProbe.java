package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.adapter.quota.QuotaDecision;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.redis.RedisSharedQuotaStore;
import com.yakim.middleware.resilio.redis.SharedQuotaConfig;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator;
import com.yakim.middleware.resilio.redis.SharedQuotaKeys;
import java.util.Arrays;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 真实 Redis Cluster 的客户端连通性探针，由集群内 Job 执行（RESILIO_ACTION=probe-cluster）。
 * <p>
 * 为什么必须在集群内跑：Cluster 通告的是集群内主机名，宿主机 JVM 连不进去；
 * 宿主侧用 redis-cli 做的演练只能证明集群本身，证明不了 Java 客户端与 Lua 判定在
 * 槽路由下依然正确。两者是不同层次的证据，不能互相替代。
 */
@Component
@ConditionalOnProperty(prefix = "resilio.probe", name = "cluster", havingValue = "true")
public class ClusterConnectivityProbe implements ApplicationRunner {

    @Override
    public void run(ApplicationArguments args) {
        String hosts = System.getenv("RESILIO_PROBE_CLUSTER_HOSTS");
        String secret = System.getenv("RESILIO_PROBE_SUBJECT_SECRET");
        if (hosts == null || hosts.isBlank() || secret == null || secret.isBlank()) {
            throw new IllegalStateException(
                    "探针缺少 RESILIO_PROBE_CLUSTER_HOSTS / RESILIO_PROBE_SUBJECT_SECRET");
        }
        LettuceConnectionFactory factory =
                new LettuceConnectionFactory(new RedisClusterConfiguration(Arrays.asList(hosts.split(","))));
        factory.afterPropertiesSet();
        factory.start();
        try {
            StringRedisTemplate template = new StringRedisTemplate(factory);
            SharedQuotaEvaluator evaluator = new SharedQuotaEvaluator(
                    SharedQuotaKeys.ofBase64Secret(secret), new RedisSharedQuotaStore(template));
            // 每次用一个新的 quotaId：GCRA 债务会留在键上，复用会让重跑结果不可预期。
            SharedQuotaRef ref = new SharedQuotaRef("probe", "cluster",
                    "run-" + System.currentTimeMillis());
            evaluator.publish(ref, new SharedQuotaConfig(1, 5, 1_000_000, 3, "gcra"),
                    SharedQuotaEvaluator.ABSENT_EPOCH);

            QuotaDecision first = evaluator.decide(ref, "alice");
            evaluator.decide(ref, "alice");
            evaluator.decide(ref, "alice");
            QuotaDecision fourth = evaluator.decide(ref, "alice");
            if (!(first instanceof QuotaDecision.Allowed)
                    || !(fourth instanceof QuotaDecision.Limited)) {
                throw new IllegalStateException(
                        "Cluster 上的共享配额判定不符合预期：" + first + " / " + fourth);
            }
            System.out.println("CLUSTER_PROBE_OK java-client cluster slot routing with Lua quota");
        } finally {
            factory.destroy();
        }
    }
}
