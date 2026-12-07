package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.yakim.middleware.resilio.controlplane.infrastructure.ConsoleListMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 管理台的审批队列与共享配额列表（只读投影）。 */
@RestController
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleListController {
    private static final int MAX_LIMIT = 200;
    private static final Set<String> STATES = Set.of("PENDING", "APPROVED", "REJECTED", "EXPIRED");

    private final ConsoleListMapper mapper;

    public ConsoleListController(ConsoleListMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * @param state 可选；只接受四个状态字面量，避免把任意字符串直接带进 SQL 比较
     */
    @GetMapping("/console/api/approvals")
    @SaCheckPermission("approval:read")
    public Map<String, Object> approvals(@RequestParam(value = "state", required = false) String state,
                                         @RequestParam(value = "limit", defaultValue = "50") int limit) {
        int size = clamp(limit);
        String normalized = state == null || state.isBlank() ? null : state.trim().toUpperCase(Locale.ROOT);
        if (normalized != null && !STATES.contains(normalized)) {
            return Map.of("items", List.of(), "limit", size, "rejectedState", state);
        }
        List<Map<String, Object>> rows = normalized == null
                ? mapper.listApprovals(size)
                : mapper.listApprovalsByState(normalized, size);

        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", row.get("id"));
            view.put("action", row.get("action"));
            view.put("targetRef", row.get("target_ref"));
            view.put("payloadHash", row.get("payload_hash"));
            view.put("reason", row.get("reason"));
            view.put("requester", row.get("requester"));
            view.put("approver", row.get("approver"));
            view.put("state", row.get("state"));
            view.put("decidedReason", row.get("decided_reason"));
            view.put("selfApproved", Boolean.TRUE.equals(row.get("self_approved")));
            view.put("expiresAt", String.valueOf(row.get("expires_at")));
            items.add(view);
        }
        return Map.of("items", items, "limit", size);
    }

    @GetMapping("/console/api/shared-quotas")
    @SaCheckPermission("quota:read")
    public Map<String, Object> quotas(@RequestParam(value = "limit", defaultValue = "50") int limit) {
        int size = clamp(limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : mapper.listQuotas(size)) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("environment", row.get("environment"));
            view.put("domain", row.get("domain"));
            view.put("quotaId", row.get("quota_id"));
            view.put("permits", row.get("permits"));
            view.put("periodMicros", row.get("period_micros"));
            view.put("burst", row.get("burst"));
            view.put("tag", row.get("tag"));
            view.put("epoch", row.get("epoch"));
            view.put("projectedEpoch", row.get("projected_epoch"));
            // 页面要能直接看出「配置已发布但还没投影到 Redis」。
            view.put("pendingProjection", !String.valueOf(row.get("epoch"))
                    .equals(String.valueOf(row.get("projected_epoch"))));
            view.put("projectionReason", row.get("projection_reason"));
            items.add(view);
        }
        return Map.of("items", items, "limit", size);
    }

    private static int clamp(int limit) {
        return Math.max(1, Math.min(limit, MAX_LIMIT));
    }
}
