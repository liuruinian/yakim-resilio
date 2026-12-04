package com.yakim.middleware.resilio.controlplane.adapter;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.controlplane.app.MachineService;
import com.yakim.middleware.resilio.controlplane.app.SharedQuotaService;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSpec;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 共享配额的发布与投影 API。仅本地联调 profile 开放，且必须显式开启。
 * <p>
 * 发布与投影是两个动作：发布只落 PG 并递增 epoch，投影才写 Redis。
 * 调用方不能指定 epoch——版本单调性由存储层保证，不接受外部注入。
 */
@RestController
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.shared-quota", name = "enabled", havingValue = "true")
public class SharedQuotaController {
    /** 与 RBAC 配置的 action 对齐；改权限只需改配置，不用改代码。 */
    private static final String QUOTA_WRITE = "quota:write";
    private static final String QUOTA_READ = "quota:read";
    private final SharedQuotaService quotas;
    private final MachineService machines;

    public SharedQuotaController(SharedQuotaService quotas, MachineService machines) {
        this.quotas = quotas;
        this.machines = machines;
    }

    @PostMapping("/api/v1/shared-quotas")
    public ResponseEntity<?> publish(HttpServletRequest request) throws IOException {
        machines.admin(request.getHeader("Authorization"), QUOTA_WRITE);
        return ResponseEntity.accepted().body(quotas.publish(spec(body(request))));
    }

    /** 由调度器或运维触发；本批不内置定时驱动，避免与既有发布任务的调度争用。 */
    @PostMapping("/api/v1/shared-quotas/project")
    public Object project(HttpServletRequest request,
                          @RequestParam(value = "limit", defaultValue = "50") int limit) {
        machines.admin(request.getHeader("Authorization"), QUOTA_WRITE);
        return quotas.project(limit);
    }

    @GetMapping("/api/v1/shared-quotas/{environment}/{domain}/{quotaId}")
    public ResponseEntity<?> view(@PathVariable("environment") String environment,
                                  @PathVariable("domain") String domain,
                                  @PathVariable("quotaId") String quotaId,
                                  HttpServletRequest request) {
        machines.admin(request.getHeader("Authorization"), QUOTA_READ);
        Object view = quotas.find(new SharedQuotaRef(environment, domain, quotaId));
        return view == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(view);
    }

    private static SharedQuotaSpec spec(Request body) {
        return new SharedQuotaSpec(
                new SharedQuotaRef(body.environment(), body.domain(), body.quotaId()),
                body.permits(), body.periodMicros(), body.burst(), body.tag());
    }

    private static Request body(HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > RuleCodec.MAX_BYTES) {
            throw new RuleCodec.Rejected(RuleCodec.Reason.TOO_LARGE);
        }
        return RuleCodec.read(RuleCodec.utf8(request.getInputStream().readNBytes(RuleCodec.MAX_BYTES + 1)),
                Request.class);
    }

    /** 请求体；缺字段交由 SharedQuotaSpec 的参数校验拒绝，不在这里给默认值。 */
    public record Request(String environment, String domain, String quotaId, long permits,
                          long periodMicros, int burst, String tag) { }
}
