package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import com.yakim.middleware.resilio.controlplane.app.SharedQuotaService;
import com.yakim.middleware.resilio.controlplane.domain.SharedQuotaSpec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台的共享配额写入口。
 * <p>
 * 与 {@code /api/v1/shared-quotas} 共用 {@link SharedQuotaService}，语义完全一致：
 * <b>发布只是写 PG 并递增 epoch，不等于 Redis 生效</b>；要让判定真正变严或变宽，
 * 必须再触发投影。页面把这两步分开，避免让人以为「保存了就等于生效」。
 * <p>
 * epoch 不接受外部注入：版本单调性由存储层的单条 UPSERT 保证，外部指定会让并发下重号。
 */
@RestController
@Profile("local-integration")
@ConditionalOnExpression("'${resilio.console.enabled:false}' == 'true' && '${resilio.shared-quota.enabled:false}' == 'true'")
public class ConsoleQuotaController {

    private final SharedQuotaService quotas;

    public ConsoleQuotaController(SharedQuotaService quotas) {
        this.quotas = quotas;
    }

    /** 字段缺失交给 {@link SharedQuotaSpec} 的参数校验拒绝，这里不给默认值。 */
    public record Write(String environment, String domain, String quotaId, long permits,
                        long periodMicros, int burst, String tag) { }

    @PostMapping("/console/api/shared-quotas")
    @SaCheckPermission("quota:write")
    public ResponseEntity<?> publish(@RequestBody Write body) {
        SharedQuotaSpec spec = new SharedQuotaSpec(
                new SharedQuotaRef(body.environment(), body.domain(), body.quotaId()),
                body.permits(), body.periodMicros(), body.burst(), body.tag());
        return ResponseEntity.accepted().body(quotas.publish(spec));
    }

    /** 投影。本批不内置定时驱动，所以由人显式触发；失败原因会原样带回，不静默标成功。 */
    @PostMapping("/console/api/shared-quotas/project")
    @SaCheckPermission("quota:write")
    public Object project(@RequestParam(value = "limit", defaultValue = "50") int limit) {
        return quotas.project(limit);
    }
}
