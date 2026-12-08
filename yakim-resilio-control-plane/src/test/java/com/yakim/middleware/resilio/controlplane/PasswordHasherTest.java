package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.security.PasswordHasher;
import org.junit.jupiter.api.Test;

class PasswordHasherTest {

    @Test
    void hashVerifiesAndSameSaltIsNotReused() {
        String first = PasswordHasher.hash("s3cret-pass");
        String second = PasswordHasher.hash("s3cret-pass");

        assertTrue(PasswordHasher.verify("s3cret-pass", first));
        assertNotEquals(first, second, "每次散列都必须用新盐，否则相同密码会得到相同散列");
        assertTrue(first.startsWith("pbkdf2$"), "格式里要带算法与迭代次数，便于将来升级强度");
    }

    @Test
    void wrongPasswordIsRejected() {
        String hash = PasswordHasher.hash("correct");
        assertFalse(PasswordHasher.verify("wrong", hash));
    }

    @Test
    void malformedOrForeignHashIsRejectedInsteadOfThrowing() {
        // 历史遗留/被篡改的散列不能让登录接口 500——一律按「认证失败」处理。
        assertFalse(PasswordHasher.verify("x", "md5$deadbeef"));
        assertFalse(PasswordHasher.verify("x", "pbkdf2$notanint$c2FsdA==$aGFzaA=="));
        assertFalse(PasswordHasher.verify("x", "pbkdf2$120000$!!!$!!!"));
        assertFalse(PasswordHasher.verify(null, PasswordHasher.hash("x")));
    }

    @Test
    void blankPasswordCannotBeHashed() {
        assertThrows(IllegalArgumentException.class, () -> PasswordHasher.hash("  "));
    }
}
