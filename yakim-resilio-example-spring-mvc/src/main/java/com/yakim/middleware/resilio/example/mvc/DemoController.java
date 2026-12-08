package com.yakim.middleware.resilio.example.mvc;

import com.yakim.middleware.resilio.spring.Governed;
import com.yakim.middleware.resilio.spring.cloud.circuitbreaker.ResilioCircuitBreakerFactory;
import java.time.Duration;
import java.util.Map;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接入样例。三个端点分别演示三种资源键来源，另加一个出站熔断：
 * <ul>
 *   <li>{@link Governed} 方法级声明——最常见写法；</li>
 *   <li>控制器方法无注解，仅靠 {@code resilio.spring.mvc.route-resources} 路由模板映射；</li>
 *   <li>未声明的路径——完全不受治理，用来对照“没配就没拦”；</li>
 *   <li>出站：用 {@code resilioCircuitBreakerFactory} 包住一次会失败的调用。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/demo")
public class DemoController {

    private static final String OUTBOUND_ID = "demoOutbound";

    private final ResilioCircuitBreakerFactory circuitBreakers;

    public DemoController(ResilioCircuitBreakerFactory circuitBreakers) {
        this.circuitBreakers = circuitBreakers;
        // 出站阈值在这里显式配置：窗口 4 次、至少 2 次调用、失败率 50% 打开、保持 60s。
        // 注意配置在首次使用前生效，之后 configure 只影响尚未创建的 id。
        circuitBreakers.configure(builder -> builder
                        .setSlidingWindowSize(4)
                        .setMinimumNumberOfCalls(2)
                        .setFailureRateThreshold(50f)
                        .setWaitDurationInOpenState(Duration.ofSeconds(60))
                        .setPermittedNumberOfCallsInHalfOpenState(1),
                OUTBOUND_ID);
    }

    /** 注解声明资源：速率额度见 application.yml 的 demo.request。 */
    @Governed(resource = "demo.request", policyId = "demo-policy")
    @GetMapping("/{id}")
    public Map<String, Object> governed(@PathVariable("id") String id) {
        return Map.of("endpoint", "governed", "id", id);
    }

    /** 无注解，由路由模板映射到 demo.mapped；额度很宽，用来证明映射生效而不是被拒。 */
    @GetMapping("/mapped/{id}")
    public Map<String, Object> mapped(@PathVariable("id") String id) {
        return Map.of("endpoint", "mapped", "id", id);
    }

    /**
     * 无注解，由路由模板映射到 demo.strict：1 小时才补一个令牌，
     * 用来做到“第二次必然 429”且不受墙钟抖动影响（测试与演示均可用）。
     */
    @GetMapping("/strict")
    public Map<String, Object> strict() {
        return Map.of("endpoint", "strict");
    }

    /** 未声明治理的路径：两级路径与 {@code /{id}} 不冲突，用来对照“没配就没拦”。 */
    @GetMapping("/public/ping")
    public Map<String, Object> unlisted() {
        return Map.of("endpoint", "unlisted");
    }

    /** 由路由映射到 demo.flaky；返回 5xx 让入站熔断累计失败。 */
    @GetMapping("/flaky")
    public ResponseEntity<Map<String, Object>> flaky(
            @RequestParam(name = "fail", defaultValue = "false") boolean fail) {
        if (fail) {
            return ResponseEntity.status(500).body(Map.of("ok", false));
        }
        return ResponseEntity.ok(Map.of("ok", true));
    }

    /** 出站熔断：下游抛错时走 fallback，而不是把异常抛给调用方。 */
    @GetMapping("/outbound")
    public Map<String, Object> outbound(
            @RequestParam(name = "fail", defaultValue = "false") boolean fail) {
        CircuitBreaker breaker = circuitBreakers.create(OUTBOUND_ID);
        String result = breaker.run(() -> remoteCall(fail), failure -> "fallback");
        return Map.of("result", result);
    }

    private static String remoteCall(boolean fail) {
        if (fail) {
            throw new IllegalStateException("模拟下游故障");
        }
        return "remote-ok";
    }
}
