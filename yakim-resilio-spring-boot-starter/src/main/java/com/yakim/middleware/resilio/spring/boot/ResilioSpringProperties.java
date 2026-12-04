package com.yakim.middleware.resilio.spring.boot;

import com.yakim.middleware.resilio.adapter.quota.QuotaFailurePolicy;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRule;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRuleSource;
import com.yakim.middleware.resilio.core.CircuitPolicy;
import com.yakim.middleware.resilio.core.LocalGuard;
import com.yakim.middleware.resilio.core.LocalPolicy;
import com.yakim.middleware.resilio.core.NanoClock;
import com.yakim.middleware.resilio.core.RateLimit;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 本地策略配置。策略 ID 缺省取资源键；参数非法时由 core 构造器在启动期抛出，不进入半可用状态。
 * 该配置只用于本地/应急，不作为日常规则管理入口；生产规则请使用 signed-snapshot。
 */
@ConfigurationProperties("resilio.spring")
public class ResilioSpringProperties {
    /**
     * 显式开关，默认关闭：未开启时不注册任何拦截器或异常解析器。
     */
    private boolean enabled;
    /**
     * 策略来源；必须显式选择，不设静默双源。
     */
    private PolicySource policySource = PolicySource.PROPERTIES;
    /**
     * 显式声明治理但无有效策略时是否拒绝；关闭则放行并放弃保护。
     */
    private boolean failOnMissingPolicy = true;
    private Mvc mvc = new Mvc();
    private Reactive reactive = new Reactive();
    private Gateway gateway = new Gateway();
    private SharedQuota sharedQuota = new SharedQuota();
    private Map<String, Policy> policies = new LinkedHashMap<>();

    /**
     * 启动期一次性构建，禁止运行期重建 Guard 冒充热更新。
     */
    public List<LocalGuard> buildGuards() {
        return policies.entrySet().stream()
                .map(entry -> new LocalGuard(entry.getValue().toLocalPolicy(entry.getKey()), NanoClock.system()))
                .toList();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public PolicySource getPolicySource() {
        return policySource;
    }

    public void setPolicySource(PolicySource policySource) {
        this.policySource = policySource;
    }

    public boolean isFailOnMissingPolicy() {
        return failOnMissingPolicy;
    }

    public void setFailOnMissingPolicy(boolean failOnMissingPolicy) {
        this.failOnMissingPolicy = failOnMissingPolicy;
    }

    public Mvc getMvc() {
        return mvc;
    }

    public void setMvc(Mvc mvc) {
        this.mvc = mvc;
    }

    public Reactive getReactive() {
        return reactive;
    }

    public void setReactive(Reactive reactive) {
        this.reactive = reactive;
    }

    public Gateway getGateway() {
        return gateway;
    }

    public void setGateway(Gateway gateway) {
        this.gateway = gateway;
    }

    public Map<String, Policy> getPolicies() {
        return policies;
    }

    public void setPolicies(Map<String, Policy> policies) {
        this.policies = policies;
    }

    public SharedQuota getSharedQuota() {
        return sharedQuota;
    }

    public void setSharedQuota(SharedQuota sharedQuota) {
        this.sharedQuota = sharedQuota;
    }

    public enum PolicySource {PROPERTIES, SIGNED_SNAPSHOT}

    public static class Mvc {
        private boolean enabled = true;
        /**
         * 路由模板到资源键的映射；键必须是模板（如 {@code /api/orders/{id}}），不能是原始 URI。
         */
        private Map<String, String> routeResources = new LinkedHashMap<>();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public Map<String, String> getRouteResources() {
            return routeResources;
        }

        public void setRouteResources(Map<String, String> routeResources) {
            this.routeResources = routeResources;
        }
    }

    public static class Reactive {
        /**
         * 路由模板到资源键的映射（WebFlux）。WebFilter 阶段无法获取处理器注解，只能按模板匹配。
         */
        private Map<String, String> routeResources = new LinkedHashMap<>();

        public Map<String, String> getRouteResources() {
            return routeResources;
        }

        public void setRouteResources(Map<String, String> routeResources) {
            this.routeResources = routeResources;
        }
    }

    public static class Gateway {
        /**
         * routeId 到资源键的映射；未列入的路由不受治理，避免网关默认拒绝全部流量。
         */
        private Map<String, String> routeResources = new LinkedHashMap<>();

        public Map<String, String> getRouteResources() {
            return routeResources;
        }

        public void setRouteResources(Map<String, String> routeResources) {
            this.routeResources = routeResources;
        }
    }

    /**
     * 主体级跨 Pod 共享配额。阈值不在配置里：权威参数由 Redis 配置键承载，
     * 这里只声明「哪些资源受保护、主体从哪里取、权威不可用时怎么办」。
     * 启用但无法构建 gate（例如缺少 Redis 客户端或对方未提供）时启动失败，不静默放弃保护。
     */
    public static class SharedQuota {
        private boolean enabled;
        /** 主体请求头；只有网关已剥离并重写该头时才安全。 */
        private String subjectHeader = "X-Resilio-Subject";
        /** 配置了规则却取不到主体时：true 拒绝（400），false 放行并放弃保护。 */
        private boolean failOnMissingSubject = true;
        /** 主体摘要的 HMAC 密钥（Base64，至少 32 字节）；轮换会使全量主体新开桶。 */
        private String subjectSecret;
        private Fallback fallback = new Fallback();
        /**
         * 规则列表。刻意不用 {@code Map<资源键, 规则>}：资源键常含 {@code :}，
         * 而 {@code :} 在 .properties 里是键值分隔符，会导致绑定被截断。
         */
        private List<QuotaRule> rules = new ArrayList<>();

        public SharedQuotaRuleSource toRuleSource() {
            Map<String, SharedQuotaRule> built = new LinkedHashMap<>();
            for (QuotaRule rule : rules) {
                String resourceKey = rule.requireResourceKey();
                if (built.put(resourceKey, rule.toRule(resourceKey)) != null) {
                    throw new IllegalStateException("资源 " + resourceKey + " 配置了重复的共享配额规则");
                }
            }
            return SharedQuotaRuleSource.of(built);
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getSubjectHeader() {
            return subjectHeader;
        }

        public void setSubjectHeader(String subjectHeader) {
            this.subjectHeader = subjectHeader;
        }

        public boolean isFailOnMissingSubject() {
            return failOnMissingSubject;
        }

        public void setFailOnMissingSubject(boolean failOnMissingSubject) {
            this.failOnMissingSubject = failOnMissingSubject;
        }

        public String getSubjectSecret() {
            return subjectSecret;
        }

        public void setSubjectSecret(String subjectSecret) {
            this.subjectSecret = subjectSecret;
        }

        public Fallback getFallback() {
            return fallback;
        }

        public void setFallback(Fallback fallback) {
            this.fallback = fallback;
        }

        public List<QuotaRule> getRules() {
            return rules;
        }

        public void setRules(List<QuotaRule> rules) {
            this.rules = rules;
        }
    }

    public static class QuotaRule {
        /** 必须与本地准入解析出的资源键一致，否则这道闸永远不会命中。 */
        private String resource;
        private String environment;
        private String domain;
        private String quotaId;
        /** 必须显式声明，没有默认值：普通业务与登录防刷的要求相反。 */
        private QuotaFailurePolicy failurePolicy;

        String requireResourceKey() {
            if (resource == null || resource.isBlank()) {
                throw new IllegalStateException("共享配额规则缺少 resource");
            }
            return resource;
        }

        SharedQuotaRule toRule(String resourceKey) {
            if (failurePolicy == null) {
                throw new IllegalStateException("资源 " + resourceKey + " 的共享配额规则缺少 failure-policy");
            }
            return new SharedQuotaRule(new SharedQuotaRef(environment, domain, quotaId), failurePolicy);
        }

        public String getResource() {
            return resource;
        }

        public void setResource(String resource) {
            this.resource = resource;
        }

        public String getEnvironment() {
            return environment;
        }

        public void setEnvironment(String environment) {
            this.environment = environment;
        }

        public String getDomain() {
            return domain;
        }

        public void setDomain(String domain) {
            this.domain = domain;
        }

        public String getQuotaId() {
            return quotaId;
        }

        public void setQuotaId(String quotaId) {
            this.quotaId = quotaId;
        }

        public QuotaFailurePolicy getFailurePolicy() {
            return failurePolicy;
        }

        public void setFailurePolicy(QuotaFailurePolicy failurePolicy) {
            this.failurePolicy = failurePolicy;
        }
    }

    /** LOCAL_FALLBACK 的每实例保底速率；默认值刻意很保守，不是共享速率的替代品。 */
    public static class Fallback {
        private long permits = 1;
        private Duration period = Duration.ofSeconds(1);
        private int burst = 1;

        public RateLimit toRateLimit() {
            return new RateLimit(permits, period, burst);
        }

        public long getPermits() {
            return permits;
        }

        public void setPermits(long permits) {
            this.permits = permits;
        }

        public Duration getPeriod() {
            return period;
        }

        public void setPeriod(Duration period) {
            this.period = period;
        }

        public int getBurst() {
            return burst;
        }

        public void setBurst(int burst) {
            this.burst = burst;
        }
    }

    public static class Policy {
        private String policyId = "";
        private int maxConcurrentCalls = 1;
        private List<RateRule> rateRules = new ArrayList<>();
        private Circuit circuit;

        LocalPolicy toLocalPolicy(String resourceKey) {
            return new LocalPolicy(resourceKey, policyId.isBlank() ? resourceKey : policyId, maxConcurrentCalls,
                    rateRules.stream().map(rule -> rule.toRateRule()).toList(),
                    circuit == null ? null : circuit.toCircuitPolicy());
        }

        public String getPolicyId() {
            return policyId;
        }

        public void setPolicyId(String policyId) {
            this.policyId = policyId;
        }

        public int getMaxConcurrentCalls() {
            return maxConcurrentCalls;
        }

        public void setMaxConcurrentCalls(int maxConcurrentCalls) {
            this.maxConcurrentCalls = maxConcurrentCalls;
        }

        public List<RateRule> getRateRules() {
            return rateRules;
        }

        public void setRateRules(List<RateRule> rateRules) {
            this.rateRules = rateRules;
        }

        public Circuit getCircuit() {
            return circuit;
        }

        public void setCircuit(Circuit circuit) {
            this.circuit = circuit;
        }
    }

    public static class RateRule {
        private String policyId;
        private long permits = 1;
        private Duration period = Duration.ofSeconds(1);
        private int burst = 1;

        LocalPolicy.RateRule toRateRule() {
            return new LocalPolicy.RateRule(policyId, new RateLimit(permits, period, burst));
        }

        public String getPolicyId() {
            return policyId;
        }

        public void setPolicyId(String policyId) {
            this.policyId = policyId;
        }

        public long getPermits() {
            return permits;
        }

        public void setPermits(long permits) {
            this.permits = permits;
        }

        public Duration getPeriod() {
            return period;
        }

        public void setPeriod(Duration period) {
            this.period = period;
        }

        public int getBurst() {
            return burst;
        }

        public void setBurst(int burst) {
            this.burst = burst;
        }
    }

    public static class Circuit {
        private CircuitPolicy.WindowType windowType = CircuitPolicy.WindowType.COUNT;
        private int windowSize = 10;
        private Duration bucket = Duration.ZERO;
        private int minCalls = 5;
        private int failureRateBps = 5_000;
        private int slowCallRateBps = 10_000;
        private Duration slowCall = Duration.ofSeconds(1);
        private Duration open = Duration.ofSeconds(10);
        private Duration openJitter = Duration.ZERO;
        private int halfOpenMaxCalls = 3;
        private Duration halfOpenMax = Duration.ofSeconds(30);

        CircuitPolicy toCircuitPolicy() {
            return new CircuitPolicy(windowType, windowSize, bucket, minCalls, failureRateBps, slowCallRateBps,
                    slowCall, open, openJitter, halfOpenMaxCalls, halfOpenMax);
        }

        public CircuitPolicy.WindowType getWindowType() {
            return windowType;
        }

        public void setWindowType(CircuitPolicy.WindowType windowType) {
            this.windowType = windowType;
        }

        public int getWindowSize() {
            return windowSize;
        }

        public void setWindowSize(int windowSize) {
            this.windowSize = windowSize;
        }

        public Duration getBucket() {
            return bucket;
        }

        public void setBucket(Duration bucket) {
            this.bucket = bucket;
        }

        public int getMinCalls() {
            return minCalls;
        }

        public void setMinCalls(int minCalls) {
            this.minCalls = minCalls;
        }

        public int getFailureRateBps() {
            return failureRateBps;
        }

        public void setFailureRateBps(int failureRateBps) {
            this.failureRateBps = failureRateBps;
        }

        public int getSlowCallRateBps() {
            return slowCallRateBps;
        }

        public void setSlowCallRateBps(int slowCallRateBps) {
            this.slowCallRateBps = slowCallRateBps;
        }

        public Duration getSlowCall() {
            return slowCall;
        }

        public void setSlowCall(Duration slowCall) {
            this.slowCall = slowCall;
        }

        public Duration getOpen() {
            return open;
        }

        public void setOpen(Duration open) {
            this.open = open;
        }

        public Duration getOpenJitter() {
            return openJitter;
        }

        public void setOpenJitter(Duration openJitter) {
            this.openJitter = openJitter;
        }

        public int getHalfOpenMaxCalls() {
            return halfOpenMaxCalls;
        }

        public void setHalfOpenMaxCalls(int halfOpenMaxCalls) {
            this.halfOpenMaxCalls = halfOpenMaxCalls;
        }

        public Duration getHalfOpenMax() {
            return halfOpenMax;
        }

        public void setHalfOpenMax(Duration halfOpenMax) {
            this.halfOpenMax = halfOpenMax;
        }
    }
}
