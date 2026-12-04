package com.yakim.middleware.resilio.rule.protocol;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * 机器身份与 ACK 协议；凭据不放入消息正文，按 HTTP Bearer 传递。
 */
public final class SdkMessages {
    private SdkMessages() {
    }

    private static void identity(RuleDocument.Scope scope, String podUid, String bootId) {
        Objects.requireNonNull(scope);
        UUID.fromString(podUid);
        UUID.fromString(bootId);
    }

    public record Register(RuleDocument.Scope scope, String podUid, String bootId, List<String> capabilities) {
        public Register {
            identity(scope, podUid, bootId);
            capabilities = List.copyOf(capabilities);
        }
    }

    public record Registration(String sessionToken, long requiredRevision) {
    }

    public record Heartbeat(RuleDocument.Scope scope, String podUid, String bootId, long revision, String checksum,
                            boolean ready) {
        public Heartbeat {
            identity(scope, podUid, bootId);
            Objects.requireNonNull(checksum);
        }
    }

    public record Ack(RuleDocument.Scope scope, String podUid, String bootId, long revision, String checksum,
                      String result, String reason, long localRevision) {
        public Ack {
            identity(scope, podUid, bootId);
            if (revision < 0 || localRevision < -1 || checksum == null || !checksum.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("ACK 版本或 checksum 非法");
            }
            if (!List.of("APPLIED", "REJECTED").contains(result)) throw new IllegalArgumentException("ACK 结果非法");
            RuleDocument.key(reason);
        }
    }
}
