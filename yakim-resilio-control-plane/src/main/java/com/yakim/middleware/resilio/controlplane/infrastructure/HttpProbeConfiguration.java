package com.yakim.middleware.resilio.controlplane.infrastructure;

import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.QuotaResponseMark;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaGate;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.redis.RedisSharedQuotaStore;
import com.yakim.middleware.resilio.redis.RuleBasedSharedQuotaGate;
import com.yakim.middleware.resilio.redis.SharedQuotaEvaluator;
import com.yakim.middleware.resilio.redis.SharedQuotaKeys;
import com.yakim.middleware.resilio.spring.GovernedResources;
import com.yakim.middleware.resilio.spring.HeaderSubjectResolver;
import com.yakim.middleware.resilio.spring.SharedQuotaInterceptor;
import com.yakim.middleware.resilio.spring.SubjectResolver;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * HTTP 层降级探针：在集群内起真实 Servlet 栈，用真实 {@link SharedQuotaInterceptor}
 * 打一次 HTTP，断言故障下响应里出现 {@code X-Resilio-Quota-Degraded}。
 * <p>
 * 关键取舍：探针不自己写响应头，而是挂真实拦截器——否则只能证明探针代码，证明不了适配器。
 * 权威指向一个必然拒绝连接的地址，复现「Redis 不可用」这个真实故障形态。
 */
@Configuration(proxyBeanMethods = false)
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.probe", name = "http", havingValue = "true")
public class HttpProbeConfiguration {

    @Bean
    public SharedQuotaRuleSource probeHttpRules() {
        return SharedQuotaRuleSource.of(Map.of("probe.quota",
                new SharedQuotaRule(new SharedQuotaRef("probe", "http", "quota"),
                        QuotaFailurePolicy.FAIL_OPEN)));
    }

    @Bean
    public SubjectResolver probeHttpSubjects() {
        return new HeaderSubjectResolver("X-Resilio-Subject");
    }

    @Bean
    public SharedQuotaGate probeHttpGate(@Value("${resilio.probe.dead-redis:127.0.0.1:6399}") String deadRedis) {
        String[] parts = deadRedis.split(":");
        LettuceConnectionFactory dead = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(parts[0], Integer.parseInt(parts[1])),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(300)).build());
        dead.afterPropertiesSet();
        dead.start();
        SharedQuotaKeys keys = SharedQuotaKeys.ofBase64Secret(
                System.getenv("RESILIO_PROBE_SUBJECT_SECRET"));
        SharedQuotaEvaluator evaluator =
                new SharedQuotaEvaluator(keys, new RedisSharedQuotaStore(new StringRedisTemplate(dead)));
        return new RuleBasedSharedQuotaGate(evaluator, keys, null);
    }

    @Bean
    public SharedQuotaInterceptor probeHttpInterceptor(SharedQuotaRuleSource probeHttpRules,
                                                       SharedQuotaGate probeHttpGate,
                                                       SubjectResolver probeHttpSubjects) {
        return new SharedQuotaInterceptor(new GovernedResources(Map.of("/probe/quota", "probe.quota")),
                probeHttpRules, probeHttpGate, probeHttpSubjects, true);
    }

    @Bean
    public WebMvcConfigurer probeHttpMvc(SharedQuotaInterceptor probeHttpInterceptor) {
        return new WebMvcConfigurer() {
            @Override
            public void addInterceptors(InterceptorRegistry registry) {
                registry.addInterceptor(probeHttpInterceptor).order(10);
            }
        };
    }

    /**
     * 用函数式端点而不是 @RestController：嵌套的 @RestController 会被组件扫描与 @Bean 双重注册，
     * 启动时直接报路径重复映射。函数式端点只注册一次，且同样经过 HandlerInterceptor。
     */
    @Bean
    public RouterFunction<ServerResponse> probeQuotaRoute() {
        return RouterFunctions.route()
                .GET("/probe/quota", request -> ServerResponse.ok().body(Map.of("ok", true)))
                .build();
    }

    /** 服务起来后自打一次：断言状态码与降级头都符合预期。 */
    @Bean
    public ApplicationRunner probeHttpRunner(@Value("${server.port:8080}") int port) {
        return args -> {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/probe/quota"))
                    .header("X-Resilio-Subject", "alice").GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            String mark = response.headers().firstValue(QuotaResponseMark.HEADER).orElse(null);
            if (response.statusCode() != 200 || !"FAIL_OPEN".equals(mark)) {
                throw new IllegalStateException("HTTP 探针不符合预期：status=" + response.statusCode()
                        + " header=" + mark + " body=" + response.body());
            }
            System.out.println("HTTP_PROBE_OK degraded header over real servlet: " + mark);
        };
    }
}
