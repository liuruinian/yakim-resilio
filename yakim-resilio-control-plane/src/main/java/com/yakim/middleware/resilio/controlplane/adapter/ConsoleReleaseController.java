package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.yakim.middleware.resilio.controlplane.domain.LocalIntegration;
import com.yakim.middleware.resilio.controlplane.infrastructure.ConsoleReleaseMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台发布列表。
 * <p>
 * 鉴权走 Sa-Token 会话（{@link SaCheckPermission}），与 {@code /api/v1/**} 的机器凭据完全分开：
 * 脚本用 bearer 打 /api/v1，页面用会话打 /console/api。同一条路径不会出现两套凭据。
 */
@RestController
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleReleaseController {
    private static final int MAX_LIMIT = 200;

    private final ConsoleReleaseMapper mapper;

    public ConsoleReleaseController(ConsoleReleaseMapper mapper) {
        this.mapper = mapper;
    }

    @GetMapping("/console/api/releases")
    @SaCheckPermission("release:read")
    public Map<String, Object> list(@RequestParam(value = "limit", defaultValue = "50") int limit) {
        int size = Math.max(1, Math.min(limit, MAX_LIMIT));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> row : mapper.listReleases(LocalIntegration.APP_ID, size)) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", row.get("id"));
            view.put("revision", row.get("revision"));
            view.put("delivery", row.get("delivery"));
            view.put("checksum", row.get("checksum"));
            long targets = number(row.get("target_count"));
            long applied = number(row.get("applied_count"));
            view.put("targetCount", targets);
            view.put("appliedCount", applied);
            // 页面要能一眼看出 PARTIAL：有目标但没全部 APPLIED。
            view.put("partial", targets > 0 && applied < targets);
            rows.add(view);
        }
        return Map.of("items", rows, "limit", size);
    }

    private static long number(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
