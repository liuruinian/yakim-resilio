package com.yakim.middleware.resilio.controlplane.app;

import com.yakim.middleware.resilio.controlplane.domain.*;
import com.yakim.middleware.resilio.rule.protocol.*;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.yakim.middleware.resilio.controlplane.domain.LocalIntegration.*;
import static com.yakim.middleware.resilio.controlplane.domain.CommandRejected.Kind.*;

/**
 * 本地角色与实例代际授权；数据库仅保存会话摘要，ACK 不信任正文中自报的身份。
 */
@Service
@Profile("local-integration")
public class MachineService {
    /** 发布链路的操作名，与 RBAC 配置里的 action 对齐。 */
    public static final String RELEASE_WRITE = "release:write";
    private final ReleaseStore store;
    private final LocalIntegration settings;
    private final AdminAuthorizer authorizer;
    private final SecureRandom random = new SecureRandom();

    public MachineService(ReleaseStore store, LocalIntegration settings, AdminAuthorizer authorizer) {
        this.store = store;
        this.settings = settings;
        this.authorizer = authorizer;
    }

    private static void scope(RuleDocument.Scope scope) {
        if (!SCOPE.equals(scope)) throw new CommandRejected(FORBIDDEN, "SCOPE_MISMATCH");
    }

    private static String token(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 263 || authorization.length() < 39) {
            throw new CommandRejected(UNAUTHORIZED, "BEARER_REQUIRED");
        }
        return authorization.substring(7);
    }

    private static boolean equal(String a, String b) {
        return MessageDigest.isEqual(RuleCodec.sha256(a).getBytes(StandardCharsets.US_ASCII), RuleCodec.sha256(b).getBytes(StandardCharsets.US_ASCII));
    }

    /** 发布类端点默认写权限；共享配额等其它端点用重载传入自己的操作。 */
    public Principal admin(String authorization) {
        return admin(authorization, RELEASE_WRITE);
    }

    /** 管理面鉴权交给 AdminAuthorizer：默认静态令牌，可切换为 OIDC + RBAC。 */
    public Principal admin(String authorization, String action) {
        return authorizer.authorize(authorization, action);
    }

    @Transactional
    public SdkMessages.Registration register(String authorization, SdkMessages.Register request) {
        String token = token(authorization);
        if (!equal(token, settings.appToken())) {
            throw new CommandRejected(equal(token, settings.adminToken()) ? FORBIDDEN : UNAUTHORIZED, "APP_CREDENTIAL_REQUIRED");
        }
        scope(request.scope());
        if (!request.capabilities().contains(RuleCodec.CAPABILITY))
            throw new CommandRejected(INVALID, "MISSING_CAPABILITY");
        var app = store.lockApplication(APP_ID);
        if (app == null || !Boolean.TRUE.equals(app.get("initialized")))
            throw new CommandRejected(NOT_READY, "NOT_INITIALIZED");
        byte[] secret = new byte[36];
        random.nextBytes(secret);
        String session = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        store.register(Map.of("appId", APP_ID, "podUid", request.podUid(), "bootId", request.bootId(), "sessionHash", RuleCodec.sha256(session)));
        return new SdkMessages.Registration(session, ((Number) app.get("revision")).longValue());
    }

    @Transactional
    public void heartbeat(String authorization, SdkMessages.Heartbeat request) {
        var instance = instance(authorization, request.scope(), request.podUid(), request.bootId());
        if (request.revision() >= 0) {
            var release = store.revision(APP_ID, request.revision());
            if (release == null || !release.get("checksum").equals(request.checksum()))
                throw new CommandRejected(CONFLICT, "UNKNOWN_APPLIED_VERSION");
        } else if (request.revision() != -1 || !request.checksum().isEmpty() || request.ready()) {
            throw new CommandRejected(INVALID, "INVALID_HEARTBEAT");
        }
        store.heartbeat(Map.of("instanceId", instance.get("id"), "revision", request.revision(), "checksum", request.checksum(), "ready", request.ready()));
    }

    @Transactional
    public void ack(String authorization, SdkMessages.Ack request) {
        var instance = instance(authorization, request.scope(), request.podUid(), request.bootId());
        var release = store.revision(APP_ID, request.revision());
        if (release == null || !release.get("checksum").equals(request.checksum()))
            throw new CommandRejected(CONFLICT, "ACK_VERSION_MISMATCH");
        String releaseId = (String) release.get("id");
        String instanceId = (String) instance.get("id");
        if (store.targetCount(releaseId, instanceId) != 1) throw new CommandRejected(CONFLICT, "NOT_A_RELEASE_TARGET");
        if (request.result().equals("APPLIED") && (request.localRevision() < 0 || !request.reason().equals("APPLIED"))) {
            throw new CommandRejected(INVALID, "INVALID_APPLIED_ACK");
        }
        var row = Map.<String, Object>of("releaseId", releaseId, "instanceId", instanceId,
                "checksum", request.checksum(), "result", request.result(), "reason", request.reason(), "localRevision", request.localRevision());
        store.insertAck(row);
        store.applyAck(row);
        if (request.result().equals("APPLIED")) store.heartbeat(Map.of("instanceId", instanceId,
                "revision", request.revision(), "checksum", request.checksum(), "ready", true));
    }

    private Map<String, Object> instance(String authorization, RuleDocument.Scope scope, String podUid, String bootId) {
        scope(scope);
        var instance = store.session(RuleCodec.sha256(token(authorization)));
        if (instance == null) throw new CommandRejected(UNAUTHORIZED, "INVALID_SESSION");
        if (!instance.get("appId").equals(APP_ID) || !instance.get("podUid").equals(podUid) || !instance.get("bootId").equals(bootId)) {
            throw new CommandRejected(FORBIDDEN, "INSTANCE_MISMATCH");
        }
        return instance;
    }
}
