package com.yakim.middleware.resilio.controlplane.adapter;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.stp.StpUtil;
import com.yakim.middleware.resilio.controlplane.app.ApprovalService;
import com.yakim.middleware.resilio.controlplane.domain.ApprovalRequest;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台的审批提交与决策。
 * <p>
 * 与 {@code /api/v1/approvals} 共用同一个 {@link ApprovalService}，不复制任何业务规则：
 * 四眼原则、payloadHash 必须匹配、驳回必须给原因，这些都在 service 里，两个入口行为一致。
 * 差别只在「操作者是谁」——这里从 Sa-Token 会话取，机器接口从 bearer 凭据取。
 */
@RestController
@Profile("local-integration")
// @ConditionalOnProperty 不可重复标注，而这里需要同时满足两个开关：
// 管理台开了但审批没开时，ApprovalService 根本不存在，注进来就会启动失败。
@ConditionalOnExpression("'${resilio.console.enabled:false}' == 'true' && '${resilio.approval.enabled:false}' == 'true'")
public class ConsoleApprovalController {

    private final ApprovalService approvals;

    public ConsoleApprovalController(ApprovalService approvals) {
        this.approvals = approvals;
    }

    public record Submit(String action, String targetRef, String reason, String payloadHash) { }

    public record Decide(boolean approve, String note, String payloadHash) { }

    @PostMapping("/console/api/approvals")
    @SaCheckPermission("approval:submit")
    public ResponseEntity<?> submit(@RequestBody Submit body) {
        String requester = StpUtil.getLoginIdAsString();
        ApprovalRequest created = approvals.submit(requester, body.action(), body.targetRef(),
                body.reason(), body.payloadHash());
        return ResponseEntity.accepted().body(view(created));
    }

    /**
     * 批注里那句话在这里同样成立：审的是内容，不是意图。所以批准必须带 payloadHash，
     * 且必须与申请时的内容哈希一致，否则 service 会以 PAYLOAD_CHANGED 拒绝。
     */
    @PostMapping("/console/api/approvals/{id}/decide")
    @SaCheckPermission("approval:decide")
    public Object decide(@PathVariable("id") String id, @RequestBody Decide body) {
        String approver = StpUtil.getLoginIdAsString();
        UUID approvalId = parse(id);
        ApprovalRequest decided = body.approve()
                ? approvals.approve(approvalId, approver, body.note(), body.payloadHash())
                : approvals.reject(approvalId, approver, body.note());
        return view(decided);
    }

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException invalid) {
            throw new CommandRejected(CommandRejected.Kind.INVALID, "INVALID_APPROVAL_ID");
        }
    }

    /** 只回审批语义，不含会话令牌或内部标识。 */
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
}
