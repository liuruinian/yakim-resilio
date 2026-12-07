package com.yakim.middleware.resilio.controlplane;

import com.yakim.middleware.resilio.controlplane.security.StaticAdminAuthorizer;

import com.yakim.middleware.resilio.controlplane.app.*;
import com.yakim.middleware.resilio.controlplane.domain.*;
import com.yakim.middleware.resilio.controlplane.infrastructure.OutboxWorker;
import com.yakim.middleware.resilio.rule.protocol.*;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.util.*;

import static com.yakim.middleware.resilio.controlplane.domain.LocalIntegration.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LocalReleaseTest {
    private final ReleaseStore store = mock(ReleaseStore.class);
    private final LocalIntegration settings;

    LocalReleaseTest() throws Exception {
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        settings = new LocalIntegration("a".repeat(48), "m".repeat(48), "localhost:8848", "publisher", "unused",
                key.getPrivate(), Map.of(KEY_ID, key.getPublic()), "serve");
    }

    private RuleDocument policy() {
        return new RuleDocument(List.of(new RuleDocument.Resource("demo.request", "demo-policy", "LOCAL", 2,
                List.of(new RuleDocument.Rate("demo-rate", 1, 1000, 1)), null)));
    }

    private MachineService machines() {
        // 默认走静态开发令牌鉴权；OIDC 路径由 OidcAuthorizerTest 覆盖。
        return new MachineService(store, settings, new StaticAdminAuthorizer(
                settings.adminToken(), settings.appToken(), "", tokenHash -> store.session((String) tokenHash)));
    }

    private String wire(long revision) {
        return RuleCodec.write(RuleCodec.sign(SCOPE, revision, policy(), KEY_ID, settings.privateKey()));
    }

    @Test
    void adminAndApplicationCredentialsCannotBeInterchanged() {
        var machines = machines();
        assertDoesNotThrow(() -> machines.admin("Bearer " + settings.adminToken()));
        assertEquals(CommandRejected.Kind.UNAUTHORIZED, assertThrows(CommandRejected.class, () -> machines.admin(null)).kind());
        assertEquals(CommandRejected.Kind.FORBIDDEN, assertThrows(CommandRejected.class,
                () -> machines.admin("Bearer " + settings.appToken())).kind());
        var registration = new SdkMessages.Register(SCOPE, UUID.randomUUID().toString(), UUID.randomUUID().toString(), List.of(RuleCodec.CAPABILITY));
        assertEquals(CommandRejected.Kind.FORBIDDEN, assertThrows(CommandRejected.class,
                () -> machines.register("Bearer " + settings.adminToken(), registration)).kind());
    }

    @Test
    void registrationStoresOnlySessionDigest() {
        var machines = machines();
        when(store.lockApplication(APP_ID)).thenReturn(Map.of("initialized", true, "revision", 7L));
        var request = new SdkMessages.Register(SCOPE, UUID.randomUUID().toString(), UUID.randomUUID().toString(), List.of(RuleCodec.CAPABILITY));
        var result = machines.register("Bearer " + settings.appToken(), request);
        assertEquals(7, result.requiredRevision());
        verify(store).register(argThat(row -> row.get("sessionHash").equals(RuleCodec.sha256(result.sessionToken()))
                && !row.containsValue(result.sessionToken())));
        assertFalse(settings.toString().contains(settings.adminToken()));
        assertFalse(settings.toString().contains(settings.appToken()));
    }

    @Test
    void ackMustMatchSessionTargetAndChecksum() {
        var machines = machines();
        String pod = UUID.randomUUID().toString(), boot = UUID.randomUUID().toString();
        String token = "s".repeat(48), instance = UUID.randomUUID().toString(), release = UUID.randomUUID().toString();
        when(store.session(RuleCodec.sha256(token))).thenReturn(Map.of("appId", APP_ID, "id", instance, "podUid", pod, "bootId", boot));
        when(store.revision(APP_ID, 1)).thenReturn(Map.of("id", release, "checksum", "a".repeat(64)));
        var good = new SdkMessages.Ack(SCOPE, pod, boot, 1, "a".repeat(64), "APPLIED", "APPLIED", 0);
        assertThrows(CommandRejected.class, () -> machines.ack("Bearer " + token, good));
        verify(store, never()).insertAck(any());
        when(store.targetCount(release, instance)).thenReturn(1);
        assertThrows(CommandRejected.class, () -> machines.ack("Bearer " + token,
                new SdkMessages.Ack(SCOPE, pod, UUID.randomUUID().toString(), 1, "a".repeat(64), "APPLIED", "APPLIED", 0)));
        assertThrows(CommandRejected.class, () -> machines.ack("Bearer " + token,
                new SdkMessages.Ack(SCOPE, pod, boot, 1, "b".repeat(64), "APPLIED", "APPLIED", 0)));
        machines.ack("Bearer " + token, good);
        verify(store, times(1)).insertAck(any());
        verify(store, times(1)).applyAck(any());
    }

    @Test
    void emptyOrIncompleteTargetSetNeverMeansApplied() {
        var service = new PublicationService(store, settings, null);
        String id = UUID.randomUUID().toString();
        when(store.release(APP_ID, id)).thenReturn(Map.of("id", id, "revision", 1, "checksum", "a".repeat(64), "delivery", "DELIVERED", "expired", false));
        when(store.targets(id)).thenReturn(List.of());
        assertEquals("PUBLISHING", service.get(id).get("status"));
        when(store.targets(id)).thenReturn(List.of(Map.of("state", "APPLIED"), Map.of("state", "PENDING")));
        assertEquals("PUBLISHING", service.get(id).get("status"));
        when(store.targets(id)).thenReturn(List.of(Map.of("state", "APPLIED"), Map.of("state", "REJECTED")));
        assertEquals("PARTIAL", service.get(id).get("status"));
        when(store.targets(id)).thenReturn(List.of(Map.of("state", "APPLIED"), Map.of("state", "APPLIED")));
        assertEquals("APPLIED", service.get(id).get("status"));
    }

    @Test
    void staleFenceCannotAdvanceDatabaseDelivery() {
        var coordinator = new OutboxCoordinator(store);
        var task = Map.<String, Object>of("id", UUID.randomUUID().toString(), "releaseId", UUID.randomUUID().toString(),
                "appId", APP_ID, "owner", UUID.randomUUID().toString(), "fence", 1, "attempts", 1);
        when(store.finish(any())).thenReturn(0);
        coordinator.finish(task, "DONE", "READ_BACK_CONFIRMED");
        verify(store, never()).delivery(anyString(), anyString());
        verify(store, never()).audit(any());
    }

    @Test
    void idempotencyPrecedesVersionConflictAndDifferentContentConflicts() {
        var service = new PublicationService(store, settings, null);
        var command = new PublicationService.Create(SCOPE, 0, policy(), "测试");
        when(store.lockApplication(APP_ID)).thenReturn(Map.of("initialized", true, "revision", 5L));
        when(store.idempotent(APP_ID, "request-1")).thenReturn(Map.of("id", "id", "revision", 1,
                "checksum", "a".repeat(64), "commandHash", RuleCodec.sha256(RuleCodec.write(command))));
        assertEquals(1, service.create("request-1", command).get("revision"));
        verify(store, never()).insertRelease(any());
        assertEquals(CommandRejected.Kind.CONFLICT, assertThrows(CommandRejected.class,
                () -> service.create("request-1", new PublicationService.Create(SCOPE, 5, policy(), "不同内容"))).kind());
    }

    @Test
    void unknownWriteResultIsReadBackWithoutRepeatedCas() throws Exception {
        var coordinator = mock(OutboxCoordinator.class);
        var transport = mock(ReleaseTransport.class);
        var task = Map.<String, Object>of("releaseId", "release");
        when(coordinator.claim(anyString())).thenReturn(task);
        String desired = wire(1);
        when(store.release(APP_ID, "release")).thenReturn(Map.of("envelope", desired));
        when(transport.read()).thenReturn(wire(0), desired);
        when(transport.compareAndSet(eq(desired), anyString())).thenThrow(new java.io.IOException("写入成功但响应丢失"));
        new OutboxWorker(coordinator, store, transport, settings, true).dispatch();
        verify(transport, times(1)).compareAndSet(eq(desired), anyString());
        verify(coordinator).finish(task, "DONE", "READ_BACK_CONFIRMED");
    }

    @Test
    void invalidRemoteDoesNotTriggerBlindPublish() throws Exception {
        var coordinator = mock(OutboxCoordinator.class);
        var transport = mock(ReleaseTransport.class);
        var task = Map.<String, Object>of("releaseId", "release");
        when(coordinator.claim(anyString())).thenReturn(task);
        when(store.release(APP_ID, "release")).thenReturn(Map.of("envelope", wire(2)));
        when(transport.read()).thenReturn(wire(0).replace("\"revision\":0", "\"revision\":1"));
        new OutboxWorker(coordinator, store, transport, settings, true).dispatch();
        verify(transport, never()).compareAndSet(anyString(), anyString());
        verify(transport, never()).createSeed(anyString());
        verify(coordinator).finish(task, "RETRY", "INVALID_SIGNATURE");
    }
}
