package com.yakim.middleware.resilio.rule.protocol;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 严格协议编解码及 JDK Ed25519；拒绝原因稳定且不携带正文、凭据或密钥。
 */
public final class RuleCodec {
    public static final int MAX_BYTES = 1024 * 1024;
    /** schemaVersion 1：单资源快照。 */
    public static final String CAPABILITY = "local.single.v1";
    /** schemaVersion 2：多资源快照，必须整体应用。 */
    public static final String MULTI_CAPABILITY = "local.multi.v1";
    public static final int CURRENT_SCHEMA = 2;
    private static final Set<String> KNOWN_CAPABILITIES = Set.of(CAPABILITY, MULTI_CAPABILITY);
    private static final ObjectMapper JSON = JsonMapper.builder(JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(32)
                            .maxStringLength(MAX_BYTES).maxNumberLength(24).build()).build())
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private RuleCodec() {
    }

    public static <T> T read(String json, Class<T> type) {
        if (json == null) throw new Rejected(Reason.MALFORMED);
        if (json.length() > MAX_BYTES || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new Rejected(Reason.TOO_LARGE);
        }
        try {
            T result = JSON.readValue(json, type);
            if (result == null) throw new Rejected(Reason.MALFORMED);
            return result;
        } catch (Exception ex) {
            throw new Rejected(Reason.MALFORMED);
        }
    }

    public static String write(Object value) {
        try {
            String result = JSON.writeValueAsString(value);
            if (result.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new Rejected(Reason.TOO_LARGE);
            return result;
        } catch (Rejected ex) {
            throw ex;
        } catch (Exception ex) {
            throw new Rejected(Reason.MALFORMED);
        }
    }

    public static String utf8(byte[] bytes) {
        if (bytes.length > MAX_BYTES) throw new Rejected(Reason.TOO_LARGE);
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (Exception ex) {
            throw new Rejected(Reason.MALFORMED);
        }
    }

    public static String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("JDK 缺少 SHA-256");
        }
    }

    public static RuleEnvelope sign(RuleDocument.Scope scope, long revision, RuleDocument policy, String keyId, PrivateKey key) {
        return sign(CURRENT_SCHEMA, scope, revision, policy, keyId, key);
    }

    /** 显式指定 schema 版本，仅供需要保留 v1 单资源兼容的调用方与测试使用。 */
    public static RuleEnvelope sign(int schemaVersion, RuleDocument.Scope scope, long revision, RuleDocument policy,
                                   String keyId, PrivateKey key) {
        if (schemaVersion == 1 && policy.policies().size() != 1) {
            throw new IllegalArgumentException("schemaVersion 1 只能承载单资源快照");
        }
        String capability = schemaVersion == 1 ? CAPABILITY : MULTI_CAPABILITY;
        byte[] payload = write(policy).getBytes(StandardCharsets.UTF_8);
        var unsigned = new RuleEnvelope(schemaVersion, scope, revision, List.of(capability), keyId,
                Base64.getEncoder().encodeToString(payload), sha256(payload), "");
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(signingBytes(unsigned));
            var envelope = new RuleEnvelope(schemaVersion, scope, revision, unsigned.minCapabilities(), keyId,
                    unsigned.payloadBase64(), unsigned.checksum(), Base64.getEncoder().encodeToString(signer.sign()));
            write(envelope);
            return envelope;
        } catch (GeneralSecurityException ex) {
            throw new IllegalArgumentException("签名密钥不可用");
        }
    }

    public static Verified verify(String wire, RuleDocument.Scope scope, Map<String, PublicKey> keys) {
        RuleEnvelope envelope = read(wire, RuleEnvelope.class);
        if (!envelope.scope().equals(scope)) throw new Rejected(Reason.SCOPE_MISMATCH);
        if (envelope.schemaVersion() != 1 && envelope.schemaVersion() != CURRENT_SCHEMA) {
            throw new Rejected(Reason.UNSUPPORTED_SCHEMA);
        }
        String required = envelope.schemaVersion() == 1 ? CAPABILITY : MULTI_CAPABILITY;
        // 声明了本 SDK 未知的能力时不猜测兼容性，直接拒绝。
        if (!KNOWN_CAPABILITIES.containsAll(envelope.minCapabilities())
                || !envelope.minCapabilities().contains(required)) {
            throw new Rejected(Reason.UNSUPPORTED_CAPABILITY);
        }
        PublicKey key = keys.get(envelope.keyId());
        if (key == null) throw new Rejected(Reason.UNKNOWN_KEY);
        byte[] payload;
        byte[] signature;
        try {
            payload = Base64.getDecoder().decode(envelope.payloadBase64());
            signature = Base64.getDecoder().decode(envelope.signatureBase64());
        } catch (IllegalArgumentException ex) {
            throw new Rejected(Reason.MALFORMED);
        }
        if (!sha256(payload).equals(envelope.checksum())) throw new Rejected(Reason.HASH_MISMATCH);
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(signingBytes(envelope));
            if (signature.length != 64 || !verifier.verify(signature)) throw new Rejected(Reason.INVALID_SIGNATURE);
        } catch (GeneralSecurityException ex) {
            throw new Rejected(Reason.INVALID_SIGNATURE);
        }
        RuleDocument document;
        try {
            document = read(utf8(payload), RuleDocument.class);
            // 多资源快照逐个编译校验；单资源也走同一路径。
            document.compileAll();
        } catch (IllegalArgumentException ex) {
            throw new Rejected(Reason.INVALID_POLICY);
        }
        return new Verified(envelope, document, wire);
    }

    private static byte[] signingBytes(RuleEnvelope envelope) {
        try {
            var buffer = new ByteArrayOutputStream();
            var output = new DataOutputStream(buffer);
            text(output, "yakim-resilio/release/v1");
            output.writeInt(envelope.schemaVersion());
            text(output, envelope.scope().workspace());
            text(output, envelope.scope().environment());
            text(output, envelope.scope().application());
            output.writeLong(envelope.revision());
            var capabilities = envelope.minCapabilities().stream().sorted().toList();
            output.writeInt(capabilities.size());
            for (String capability : capabilities) text(output, capability);
            text(output, envelope.keyId());
            text(output, envelope.checksum());
            output.flush();
            return buffer.toByteArray();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("签名编码失败");
        }
    }

    private static void text(DataOutputStream output, String value) throws java.io.IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        output.writeInt(bytes.length);
        output.write(bytes);
    }

    public static PublicKey publicKey(String encoded) {
        try {
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(encoded)));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("公钥配置非法");
        }
    }

    public static PrivateKey privateKey(String encoded) {
        try {
            return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)));
        } catch (GeneralSecurityException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("私钥配置非法");
        }
    }

    public enum Reason {
        MALFORMED, TOO_LARGE, SCOPE_MISMATCH, UNSUPPORTED_SCHEMA, UNSUPPORTED_CAPABILITY,
        UNKNOWN_KEY, HASH_MISMATCH, INVALID_SIGNATURE, INVALID_POLICY
    }

    public static final class Rejected extends IllegalArgumentException {
        private final Reason reason;

        public Rejected(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    public record Verified(RuleEnvelope envelope, RuleDocument document, String wire) {
    }
}
