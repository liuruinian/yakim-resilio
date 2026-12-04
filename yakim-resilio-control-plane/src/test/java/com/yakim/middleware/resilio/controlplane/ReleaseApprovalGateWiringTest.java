package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.yakim.middleware.resilio.controlplane.app.PublicationService;
import com.yakim.middleware.resilio.controlplane.domain.CommandRejected;
import com.yakim.middleware.resilio.controlplane.domain.LocalIntegration;
import com.yakim.middleware.resilio.controlplane.domain.ReleaseApprovalGate;
import com.yakim.middleware.resilio.controlplane.domain.ReleaseStore;
import com.yakim.middleware.resilio.rule.protocol.RuleCodec;
import com.yakim.middleware.resilio.rule.protocol.RuleDocument;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 审批是否真的挡住了发布。
 * <p>
 * 存在理由：闸门本身、SQL 查询、审批状态机都有各自测试，但「发布入口有没有调用它」
 * 只有在这里能验证——没接上的闸门和没有闸门，行为完全一样。
 */
class ReleaseApprovalGateWiringTest {
    /** 必须用真实 scope：create 会先做本地校验，scope 不符会先于审批闸门报 SCOPE_MISMATCH。 */
    private static final RuleDocument.Scope SCOPE = LocalIntegration.SCOPE;
    private static final String APP_ID = LocalIntegration.APP_ID;

    private final ReleaseStore store = mock(ReleaseStore.class);
    private final LocalIntegration settings = mock(LocalIntegration.class);

    @Test
    void createIsRejectedWhenNoApprovalMatches() {
        ReleaseApprovalGate gate = (action, target, hash) -> {
            throw new CommandRejected(CommandRejected.Kind.FORBIDDEN, "APPROVAL_REQUIRED");
        };
        PublicationService service = new PublicationService(store, settings, gate);

        CommandRejected rejected = assertThrows(CommandRejected.class,
                () -> service.create("request-1", new PublicationService.Create(SCOPE, 0, policy(), "例行发布")));

        assertEquals("APPROVAL_REQUIRED", rejected.getMessage());
        // 关键：被拒时不能在库里留下任何发布痕迹。
        verify(store, never()).insertRelease(any());
        verify(store, never()).advance(any(), anyLong());
    }

    @Test
    void gateReceivesTheExactCommandHashThatWillBePublished() {
        // 用记录型闸门反推：闸门收到的 hash 必须等于发布命令自身的 hash，
        // 否则「批准的内容」与「执行的内容」就是两套口径。
        StringBuilder captured = new StringBuilder();
        ReleaseApprovalGate gate = (action, target, hash) -> {
            captured.append(action).append('|').append(target).append('|').append(hash);
            throw new CommandRejected(CommandRejected.Kind.FORBIDDEN, "APPROVAL_REQUIRED");
        };
        PublicationService service = new PublicationService(store, settings, gate);
        PublicationService.Create command = new PublicationService.Create(SCOPE, 0, policy(), "例行发布");

        assertThrows(CommandRejected.class, () -> service.create("request-1", command));

        String expectedHash = RuleCodec.sha256(RuleCodec.write(command));
        assertEquals(PublicationService.ACTION_CREATE + "|" + APP_ID + "|" + expectedHash, captured.toString());
    }

    @Test
    void createProceedsWhenTheGatePasses() throws Exception {
        PublicationService service = new PublicationService(store, settings, (action, target, hash) -> { });
        // Mockito 对 Map 返回值默认给空 Map，而幂等检查依赖 null 表示「没有重复」。
        when(store.idempotent(APP_ID, "request-1")).thenReturn(null);
        when(store.lockApplication(APP_ID)).thenReturn(Map.of("initialized", true, "revision", 0L));
        when(store.revision(APP_ID, 0L)).thenReturn(Map.of("payload", RuleCodec.write(policy())));
        // 新版本要真签名，否则验签链路的入口就是空的。
        java.security.KeyPair keys = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        when(settings.privateKey()).thenReturn((java.security.PrivateKey) keys.getPrivate());

        Map<String, Object> result = service.create("request-1",
                new PublicationService.Create(SCOPE, 0, policy(), "例行发布"));

        assertEquals(1L, result.get("revision"));
        verify(store).insertRelease(any());
    }

    private static RuleDocument policy() {
        return new RuleDocument(List.of(
                new RuleDocument.Resource("demo.request", "demo-policy", "LOCAL", 2,
                        List.of(new RuleDocument.Rate("demo-rate", 1, 1000, 1)), null)));
    }
}
