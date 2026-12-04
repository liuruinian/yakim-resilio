package com.yakim.middleware.resilio.controlplane.adapter;

import com.yakim.middleware.resilio.controlplane.app.ApprovalService;
import com.yakim.middleware.resilio.controlplane.app.AuditExportService;
import com.yakim.middleware.resilio.controlplane.app.MachineService;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalRequest;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审批接口。三个动作各自一个权限点：提交、决策、查看互不包含。
 * <p>
 * 决策接口必须带上 {@code payloadHash}：审批的是内容，不是意图。
 */
@RestController
@Profile("local-integration")
@ConditionalOnProperty(prefix = "resilio.approval", name = "enabled", havingValue = "true")
public class ApprovalController {
    private static final String SUBMIT = "approval:submit";
    private static final String DECIDE = "approval:decide";
    private static final String READ = "approval:read";
    private static final String AUDIT_READ = "audit:read";

    private final ApprovalService approvals;
    private final AuditExportService exports;
    private final MachineService machines;

    public ApprovalController(ApprovalService approvals, AuditExportService exports, MachineService machines) {
        this.approvals = approvals;
        this.exports = exports;
        this.machines = machines;
    }

    @PostMapping("/api/v1/approvals")
    public ResponseEntity<?> submit(HttpServletRequest request) throws IOException {
        String requester = machines.admin(request.getHeader("Authorization"), SUBMIT).subject();
        Submit body = body(request, Submit.class);
        ApprovalRequest created = approvals.submit(requester, body.action(), body.targetRef(),
                body.reason(), body.payloadHash());
        return ResponseEntity.accepted().body(view(created));
    }

    @PostMapping("/api/v1/approvals/{id}/decide")
    public Object decide(@PathVariable("id") String id, HttpServletRequest request) throws IOException {
        String approver = machines.admin(request.getHeader("Authorization"), DECIDE).subject();
        Decide body = body(request, Decide.class);
        UUID approvalId = parse(id);
        ApprovalRequest decided = body.approve()
                ? approvals.approve(approvalId, approver, body.note(), body.payloadHash())
                : approvals.reject(approvalId, approver, body.note());
        return view(decided);
    }

    @GetMapping("/api/v1/approvals/{id}")
    public Object get(@PathVariable("id") String id, HttpServletRequest request) {
        machines.admin(request.getHeader("Authorization"), READ);
        return approvals.find(parse(id)).map(ApprovalController::view).orElseThrow(
                () -> new CommandRejected(CommandRejected.Kind.NOT_FOUND, "APPROVAL_NOT_FOUND"));
    }

    /**
     * 审计导出。用 {@code audit:read} 独立授权：能看审批不等于能批量拿走全量审计记录。
     */
    @GetMapping("/api/v1/audits/security")
    public ResponseEntity<String> exportAudits(HttpServletRequest request,
                                               @org.springframework.web.bind.annotation.RequestParam(
                                                       value = "since", required = false) String since,
                                               @org.springframework.web.bind.annotation.RequestParam(
                                                       value = "until", required = false) String until,
                                               @org.springframework.web.bind.annotation.RequestParam(
                                                       value = "limit", defaultValue = "1000") int limit) {
        machines.admin(request.getHeader("Authorization"), AUDIT_READ);
        String csv = exports.export(parseInstant(since), parseInstant(until), limit);
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=security-audit.csv")
                .header("Content-Type", "text/csv; charset=UTF-8")
                .body(csv);
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException invalid) {
            // 只接受 ISO-8601，避免时区与格式差异把区间静默解释错。
            throw new CommandRejected(CommandRejected.Kind.INVALID, "INVALID_TIME_FORMAT");
        }
    }

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            throw new CommandRejected(CommandRejected.Kind.INVALID, "INVALID_APPROVAL_ID");
        }
    }

    /** 返回体只含审批语义，不含令牌或内部哈希以外的东西。 */
    private static Map<String, Object> view(ApprovalRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", request.id().toString());
        body.put("action", request.action());
        body.put("targetRef", request.targetRef());
        body.put("payloadHash", request.payloadHash());
        body.put("state", request.state().name());
        body.put("requester", request.requester());
        body.put("approver", request.approver());
        body.put("decidedReason", request.decidedReason());
        body.put("selfApproved", request.selfApproved());
        body.put("expiresAt", request.expiresAt().toString());
        return body;
    }

    private static <T> T body(HttpServletRequest request, Class<T> type) throws IOException {
        if (request.getContentLengthLong() > RuleCodec.MAX_BYTES) {
            throw new RuleCodec.Rejected(RuleCodec.Reason.TOO_LARGE);
        }
        return RuleCodec.read(RuleCodec.utf8(request.getInputStream().readNBytes(RuleCodec.MAX_BYTES + 1)), type);
    }

    public record Submit(String action, String targetRef, String reason, String payloadHash) { }

    public record Decide(boolean approve, String note, String payloadHash) { }
}
