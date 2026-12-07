package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.yakim.middleware.resilio.controlplane.app.PublicationService;
import com.yakim.middleware.resilio.controlplane.domain.LocalIntegration;
import com.yakim.middleware.resilio.controlplane.infrastructure.ConsoleReleaseMapper;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台的发布命令：草稿、内容哈希、发版。
 * <p>
 * 发版在页面这边走会话（{@code release:write}），不复用 {@code /api/v1}：
 * 那条路径要机器 bearer 凭据，而页面只有 Sa-Token 会话，硬塞会让两套凭据互相污染。
 * 业务规则仍然全部复用 {@link PublicationService}，包括审批闸门。
 */
@RestController
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.console", name = "enabled", havingValue = "true")
public class ConsoleReleaseCommandController {

    private final ConsoleReleaseMapper mapper;
    private final PublicationService publications;

    public ConsoleReleaseCommandController(ConsoleReleaseMapper mapper, PublicationService publications) {
        this.mapper = mapper;
        this.publications = publications;
    }

    /**
     * 新建发布的草稿：当前 scope、最新版本号、最新一版的策略文档。
     * 前端只需在文档上改，不必自己拼 scope 和版本——这两项写错的表现都是难懂的业务错误。
     */
    @GetMapping("/console/api/releases/draft")
    @SaCheckPermission("release:read")
    public Map<String, Object> draft() {
        Map<String, Object> latest = mapper.latest(LocalIntegration.APP_ID);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("applicationId", LocalIntegration.APP_ID);
        body.put("scope", Map.of("workspace", LocalIntegration.SCOPE.workspace(),
                "environment", LocalIntegration.SCOPE.environment(),
                "application", LocalIntegration.SCOPE.application()));
        if (latest == null) {
            body.put("expectedRevision", 0L);
            body.put("policy", Map.of("policies", java.util.List.of()));
            return body;
        }
        body.put("expectedRevision", latest.get("revision"));
        body.put("policy", decodeEnvelope(latest.get("envelope")));
        return body;
    }

    @PostMapping("/console/api/releases/command-hash")
    @SaCheckPermission("release:read")
    public Map<String, Object> commandHash(@RequestBody PublicationService.Create command) {
        String hash = RuleCodec.sha256(RuleCodec.write(command));
        return Map.of("action", PublicationService.ACTION_CREATE, "commandHash", hash,
                "expectedRevision", command.expectedRevision());
    }

    /**
     * 会话态发版。{@code Idempotency-Key} 仍由调用方提供：页面用 {@code crypto.randomUUID()}
     * 生成一次并复用，避免用户重复点击造成两次真实发布。
     */
    @PostMapping("/console/api/releases")
    @SaCheckPermission("release:write")
    public ResponseEntity<?> create(@RequestBody PublicationService.Create command,
                                    HttpServletRequest request) throws IOException {
        String key = request.getHeader("Idempotency-Key");
        return ResponseEntity.accepted().body(publications.create(key, command));
    }

    /** 信封里的策略文档是 base64 的 payload，不是明文 JSON。 */
    private static Object decodeEnvelope(Object envelope) {
        try {
            Map<?, ?> parsed = RuleCodec.read(String.valueOf(envelope), Map.class);
            String payload = String.valueOf(parsed.get("payloadBase64"));
            return RuleCodec.read(new String(Base64.getDecoder().decode(payload),
                    java.nio.charset.StandardCharsets.UTF_8), Map.class);
        } catch (RuntimeException broken) {
            // 草稿解不出来不阻断页面：给空文档，让人用文本块自己贴。
            return Map.of("policies", java.util.List.of());
        }
    }
}
