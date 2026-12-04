package com.yakim.middleware.resilio.rule.protocol;

import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RuleCodecTest {
    private final RuleDocument.Scope scope = new RuleDocument.Scope("local", "integration", "demo-local");

    private static RuleDocument policy() {
        return new RuleDocument(List.of(new RuleDocument.Resource("demo.request", "p", "LOCAL", 2,
                List.of(new RuleDocument.Rate("r", 1, 1_000_000_000, 1)), null)));
    }

    @Test
    void realEd25519RoundTripAndWhitespaceIndependence() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var envelope = RuleCodec.sign(scope, 41, policy(), "key-1", keys.getPrivate());
        String wire = RuleCodec.write(envelope);
        var verified = RuleCodec.verify(" \n" + wire + "\t", scope, Map.of("key-1", keys.getPublic()));
        assertEquals(41, verified.envelope().revision());
        assertEquals(policy(), verified.document());
        assertEquals(RuleCodec.sha256(Base64.getDecoder().decode(envelope.payloadBase64())), envelope.checksum());
    }

    @Test
    void allSignedMetadataAndPayloadAreProtected() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var envelope = RuleCodec.sign(scope, 41, policy(), "key-1", keys.getPrivate());
        String wire = RuleCodec.write(envelope);
        var trusted = Map.of("key-1", keys.getPublic(), "key-2", keys.getPublic());
        for (String forged : List.of(wire.replace("\"revision\":41", "\"revision\":42"),
                wire.replace("\"keyId\":\"key-1\"", "\"keyId\":\"key-2\""),
                // 追加一个本 SDK 已知的能力，不会触发能力前置检查，只能由签名验证拦住。
                wire.replace("[\"local.multi.v1\"]", "[\"local.multi.v1\",\"local.single.v1\"]"))) {
            assertEquals(RuleCodec.Reason.INVALID_SIGNATURE,
                    assertThrows(RuleCodec.Rejected.class, () -> RuleCodec.verify(forged, scope, trusted)).reason());
        }
        var changed = new RuleEnvelope(2, scope, 41, envelope.minCapabilities(), "key-1",
                Base64.getEncoder().encodeToString("{}".getBytes()), envelope.checksum(), envelope.signatureBase64());
        assertEquals(RuleCodec.Reason.HASH_MISMATCH,
                assertThrows(RuleCodec.Rejected.class, () -> RuleCodec.verify(RuleCodec.write(changed), scope, trusted)).reason());
    }

    @Test
    void scopeSchemaCapabilityAndUnknownKeysAreRejected() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        String wire = RuleCodec.write(RuleCodec.sign(scope, 0, policy(), "key-1", keys.getPrivate()));
        assertEquals(RuleCodec.Reason.SCOPE_MISMATCH, assertThrows(RuleCodec.Rejected.class,
                () -> RuleCodec.verify(wire, new RuleDocument.Scope("other", "integration", "demo-local"), Map.of("key-1", keys.getPublic()))).reason());
        assertEquals(RuleCodec.Reason.UNKNOWN_KEY, assertThrows(RuleCodec.Rejected.class,
                () -> RuleCodec.verify(wire, scope, Map.of())).reason());
        assertEquals(RuleCodec.Reason.UNSUPPORTED_SCHEMA, assertThrows(RuleCodec.Rejected.class,
                () -> RuleCodec.verify(wire.replace("\"schemaVersion\":2", "\"schemaVersion\":3"), scope, Map.of("key-1", keys.getPublic()))).reason());
        assertEquals(RuleCodec.Reason.UNSUPPORTED_CAPABILITY, assertThrows(RuleCodec.Rejected.class,
                () -> RuleCodec.verify(wire.replace("local.multi.v1", "redis.shared.v1"), scope, Map.of("key-1", keys.getPublic()))).reason());
    }

    @Test void v1SingleResourceEnvelopesRemainVerifiable() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var v1 = RuleCodec.sign(1, scope, 7, policy(), "key-1", keys.getPrivate());
        assertEquals(1, v1.schemaVersion());
        assertEquals(List.of(RuleCodec.CAPABILITY), v1.minCapabilities());
        var verified = RuleCodec.verify(RuleCodec.write(v1), scope, Map.of("key-1", keys.getPublic()));
        assertEquals(policy(), verified.document());
        // v1 不能承载多资源快照。
        assertThrows(IllegalArgumentException.class, () -> RuleCodec.sign(1, scope, 1,
                new RuleDocument(List.of(resource("a"), resource("b"))), "key-1", keys.getPrivate()));
    }

    @Test void v2CapabilityIsRequiredForMultiResourceSnapshot() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var multi = new RuleDocument(List.of(resource("a.one"), resource("b.two")));
        var envelope = RuleCodec.sign(scope, 3, multi, "key-1", keys.getPrivate());
        assertEquals(2, envelope.schemaVersion());
        assertEquals(2, RuleCodec.verify(RuleCodec.write(envelope), scope,
                Map.of("key-1", keys.getPublic())).document().compileAll().size());
        // 声明为单资源能力时拒绘多资源快照。
        var downgraded = new RuleEnvelope(2, scope, 3, List.of(RuleCodec.CAPABILITY), "key-1",
                envelope.payloadBase64(), envelope.checksum(), envelope.signatureBase64());
        assertEquals(RuleCodec.Reason.UNSUPPORTED_CAPABILITY, assertThrows(RuleCodec.Rejected.class,
                () -> RuleCodec.verify(RuleCodec.write(downgraded), scope, Map.of("key-1", keys.getPublic()))).reason());
    }

    @Test void duplicateResourceKeyAndTooManyResourcesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new RuleDocument(List.of(resource("same"), resource("same"))));
        assertThrows(IllegalArgumentException.class, () -> new RuleDocument(List.of()));
        var many = new java.util.ArrayList<RuleDocument.Resource>();
        for (int i = 0; i <= RuleDocument.MAX_RESOURCES; i++) many.add(resource("r" + i));
        assertThrows(IllegalArgumentException.class, () -> new RuleDocument(many));
    }

    private static RuleDocument.Resource resource(String key) {
        return new RuleDocument.Resource(key, "p", "LOCAL", 2,
                List.of(new RuleDocument.Rate("rate", 1, 1_000_000_000, 1)), null);
    }

    @Test
    void strictJsonRejectsDuplicateUnknownCoercionMissingAndTrailingInput() {
        String valid = RuleCodec.write(policy());
        for (String invalid : List.of(valid + "{}", valid.replace("\"maxConcurrentCalls\":2", "\"maxConcurrentCalls\":2,\"maxConcurrentCalls\":3"),
                valid.replace("\"maxConcurrentCalls\":2", "\"maxConcurrentCalls\":\"2\""),
                valid.replace("\"maxConcurrentCalls\":2", "\"maxConcurrentCalls\":2.5"),
                valid.replace("\"maxConcurrentCalls\":2,", ""), valid.replace("\"maxConcurrentCalls\":2", "\"maxConcurrentCalls\":null"),
                valid.replace("\"mode\":\"LOCAL\"", "\"mode\":\"LOCAL\",\"unknown\":true"),
                valid.replace("1000000000", "9223372036854775808"), "{\"policies\":[]}", "null")) {
            assertThrows(RuleCodec.Rejected.class, () -> RuleCodec.read(invalid, RuleDocument.class), invalid);
        }
        assertThrows(RuleCodec.Rejected.class, () -> RuleCodec.read(" ".repeat(RuleCodec.MAX_BYTES + 1), RuleDocument.class));
        assertThrows(RuleCodec.Rejected.class, () -> RuleCodec.utf8(new byte[]{(byte) 0xc0, (byte) 0xaf}));
    }

    @Test
    void publicPrivateKeyEncodingRoundTripsAndWrongKeyFails() throws Exception {
        var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var other = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        var privateKey = RuleCodec.privateKey(Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded()));
        var publicKey = RuleCodec.publicKey(Base64.getEncoder().encodeToString(keys.getPublic().getEncoded()));
        String wire = RuleCodec.write(RuleCodec.sign(scope, 1, policy(), "key", privateKey));
        assertNotNull(RuleCodec.verify(wire, scope, Map.of("key", publicKey)));
        assertEquals(RuleCodec.Reason.INVALID_SIGNATURE, assertThrows(RuleCodec.Rejected.class,
                () -> RuleCodec.verify(wire, scope, Map.of("key", other.getPublic()))).reason());
        assertThrows(IllegalArgumentException.class, () -> RuleCodec.publicKey("invalid"));
        assertThrows(IllegalArgumentException.class, () -> RuleCodec.privateKey("invalid"));
    }
}
