package com.yakim.middleware.resilio.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.adapter.quota.SharedQuotaRef;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SharedQuotaKeysTest {
    private static final byte[] SECRET = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8);
    private static final SharedQuotaRef REF = new SharedQuotaRef("prod", "login", "sms-code");

    @Test
    void configAndStateShareOneHashTagSoTheyLandInTheSameSlot() {
        SharedQuotaKeys keys = new SharedQuotaKeys(SECRET);
        String configKey = keys.configKey(REF);
        String stateKey = keys.stateKey(REF, "13800000000");
        String tag = keys.hashTag(REF);

        assertTrue(configKey.startsWith(tag + ":"));
        assertTrue(stateKey.startsWith(tag + ":"));
        assertEquals(tag, tagOf(configKey));
        assertEquals(tagOf(stateKey), tagOf(configKey));
    }

    @Test
    void differentQuotaIdsMustNotShareStateSpace() {
        SharedQuotaKeys keys = new SharedQuotaKeys(SECRET);
        String a = keys.hashTag(new SharedQuotaRef("prod", "login", "sms-code"));
        String b = keys.hashTag(new SharedQuotaRef("prod", "login", "pwd-retry"));
        assertNotEquals(a, b);
    }

    @Test
    void identityIsCaseSensitiveOnDomainButStableAcrossInstances() {
        SharedQuotaKeys keys = new SharedQuotaKeys(SECRET);
        SharedQuotaRef same = new SharedQuotaRef("prod", "login", "sms-code");
        assertEquals(keys.hashTag(REF), keys.hashTag(same));
        assertNotEquals(keys.hashTag(REF), keys.hashTag(new SharedQuotaRef("prod", "Login", "sms-code")));
    }

    @Test
    void subjectNeverAppearsInKeyAndDifferentSubjectsGetDifferentKeys() {
        SharedQuotaKeys keys = new SharedQuotaKeys(SECRET);
        String alice = keys.stateKey(REF, "13800000000");
        String bob = keys.stateKey(REF, "13900000000");
        assertNotEquals(alice, bob);
        assertFalse(alice.contains("13800000000"));
    }

    @Test
    void differentSecretsProduceDifferentSubjectBuckets() {
        SharedQuotaKeys first = new SharedQuotaKeys(SECRET);
        SharedQuotaKeys second = new SharedQuotaKeys("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8));
        assertNotEquals(first.stateKey(REF, "13800000000"), second.stateKey(REF, "13800000000"));
    }

    @Test
    void rejectsWeakSecretsAndIllegalIdentity() {
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaKeys(new byte[31]));
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaRef("", "login", "sms"));
        assertThrows(IllegalArgumentException.class, () -> new SharedQuotaRef("prod", "lo gin", "sms"));
        assertThrows(IllegalArgumentException.class,
                () -> new SharedQuotaRef("prod", "login", "x".repeat(65)));
    }

    @Test
    void rejectsBlankOrOversizedSubject() {
        SharedQuotaKeys keys = new SharedQuotaKeys(SECRET);
        assertThrows(IllegalArgumentException.class, () -> keys.stateKey(REF, " "));
        assertThrows(IllegalArgumentException.class, () -> keys.stateKey(REF, null));
        assertThrows(IllegalArgumentException.class, () -> keys.stateKey(REF, "x".repeat(513)));
    }

    private static String tagOf(String key) {
        int open = key.indexOf('{');
        int close = key.indexOf('}');
        return key.substring(open, close + 1);
    }

    @Test
    void sameHashTagMeansSameClusterSlot() {
        // 用 Redis Cluster 的 CRC16(XMODEM) 自行算 slot：单节点无法执行 CLUSTER KEYSLOT，
        // 但 slot 算法是确定的，可在这里断言「同 tag 必然同 slot」。
        SharedQuotaKeys keys = new SharedQuotaKeys(SECRET);
        int configSlot = slotOf(keys.configKey(REF));
        assertEquals(configSlot, slotOf(keys.stateKey(REF, "13800000000")));
        assertEquals(configSlot, slotOf(keys.stateKey(REF, "13900000000")));
    }

    private static int slotOf(String key) {
        String tag = tagOf(key);
        String effective = tag.length() > 2 ? tag.substring(1, tag.length() - 1) : key;
        int crc = 0;
        for (byte b : effective.getBytes(StandardCharsets.UTF_8)) {
            crc ^= (b & 0xFF) << 8;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x1021) : (crc << 1);
                crc &= 0xFFFF;
            }
        }
        return crc % 16384;
    }
}
