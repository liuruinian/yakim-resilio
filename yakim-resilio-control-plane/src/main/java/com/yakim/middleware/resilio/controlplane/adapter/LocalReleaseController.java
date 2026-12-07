package com.yakim.middleware.resilio.controlplane.adapter;

import com.yakim.middleware.resilio.controlplane.app.*;
import com.yakim.middleware.resilio.rule.protocol.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;

/**
 * 仅本地联调 API；身份校验交给应用层，HTTP 层不访问 Mapper。
 */
@RestController
@Profile("local-integration")
public class LocalReleaseController {
    private final PublicationService publications;
    private final MachineService machines;

    public LocalReleaseController(PublicationService publications, MachineService machines) {
        this.publications = publications;
        this.machines = machines;
    }

    private static String auth(HttpServletRequest request) {
        return request.getHeader("Authorization");
    }

    private static <T> T body(HttpServletRequest request, Class<T> type) throws IOException {
        if (request.getContentLengthLong() > RuleCodec.MAX_BYTES)
            throw new RuleCodec.Rejected(RuleCodec.Reason.TOO_LARGE);
        return RuleCodec.read(RuleCodec.utf8(request.getInputStream().readNBytes(RuleCodec.MAX_BYTES + 1)), type);
    }

    /**
     * 发布命令的内容哈希（含回滚）。验收与自动化脚本需要它和发布端同一个口径来算审批哈希，
     * 自己另写一份序列化必然漂移。带 {@code sourceId} 时按回滚公式计算。
     */
    @PostMapping("/api/v1/releases/command-hash")
    public Map<String, Object> commandHash(HttpServletRequest request,
                                           @RequestParam(value = "sourceId", required = false) String sourceId)
            throws IOException {
        machines.admin(auth(request));
        if (sourceId == null || sourceId.isBlank()) {
            PublicationService.Create command = body(request, PublicationService.Create.class);
            return Map.of("action", PublicationService.ACTION_CREATE,
                    "commandHash", RuleCodec.sha256(RuleCodec.write(command)));
        }
        PublicationService.Rollback command = body(request, PublicationService.Rollback.class);
        return Map.of("action", PublicationService.ACTION_ROLLBACK,
                "commandHash", RuleCodec.sha256(sourceId + "\n" + RuleCodec.write(command)));
    }

    @PostMapping("/api/v1/releases/create")
    public ResponseEntity<?> create(HttpServletRequest request) throws IOException {
        machines.admin(auth(request));
        return ResponseEntity.accepted().body(publications.create(request.getHeader("Idempotency-Key"), body(request, PublicationService.Create.class)));
    }

    @PostMapping("/api/v1/releases/{id}/rollback")
    public ResponseEntity<?> rollback(@PathVariable("id") String id, HttpServletRequest request) throws IOException {
        machines.admin(auth(request));
        return ResponseEntity.accepted().body(publications.rollback(id, request.getHeader("Idempotency-Key"), body(request, PublicationService.Rollback.class)));
    }

    @GetMapping("/api/v1/releases/{id}")
    public Object release(@PathVariable("id") String id, HttpServletRequest request) {
        machines.admin(auth(request));
        return publications.get(id);
    }

    @GetMapping("/api/v1/releases/{id}/acks")
    public Object acks(@PathVariable("id") String id, HttpServletRequest request) {
        machines.admin(auth(request));
        return publications.get(id).get("targets");
    }

    @GetMapping("/api/v1/instances")
    public Object instances(HttpServletRequest request) {
        machines.admin(auth(request));
        return publications.instances();
    }

    @GetMapping("/api/v1/audits")
    public Object audits(HttpServletRequest request) {
        machines.admin(auth(request));
        return publications.audits();
    }

    @PostMapping("/sdk/v1/register")
    public Object register(HttpServletRequest request) throws IOException {
        return machines.register(auth(request), body(request, SdkMessages.Register.class));
    }

    @PostMapping("/sdk/v1/heartbeat")
    public Object heartbeat(HttpServletRequest request) throws IOException {
        machines.heartbeat(auth(request), body(request, SdkMessages.Heartbeat.class));
        return Map.of("accepted", true);
    }

    @PostMapping("/sdk/v1/ack")
    public Object ack(HttpServletRequest request) throws IOException {
        machines.ack(auth(request), body(request, SdkMessages.Ack.class));
        return Map.of("accepted", true);
    }
}
