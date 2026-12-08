package com.yakim.middleware.resilio.controlplane;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.yakim.middleware.resilio.controlplane.security.ClientIpResolver;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientIpResolverTest {

    private static MockHttpServletRequest request(String remote, String forwarded) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remote);
        if (forwarded != null) request.addHeader("X-Forwarded-For", forwarded);
        return request;
    }

    @Test
    void withoutTrustOnlyRemoteAddressIsUsed() {
        var resolver = new ClientIpResolver(false, List.of());
        assertEquals("198.51.100.7",
                resolver.resolve(request("198.51.100.7", "1.2.3.4")));
    }

    @Test
    void withTrustTheFirstUntrustedHopFromTheRightWins() {
        var resolver = new ClientIpResolver(true, List.of("10.0.0.1", "10.0.0.2"));
        // 客户端自填 1.2.3.4，真实来源由代理追加：右向左跳过 10.0.0.2/10.0.0.1。
        assertEquals("203.0.113.9",
                resolver.resolve(request("10.0.0.2", "1.2.3.4, 203.0.113.9, 10.0.0.1, 10.0.0.2")));
    }

    @Test
    void allTrustedHopsFallBackToLeftmostAndMissingHeaderUsesRemote() {
        var resolver = new ClientIpResolver(true, List.of("10.0.0.1"));
        assertEquals("10.0.0.9",
                resolver.resolve(request("10.0.0.1", "10.0.0.9, 10.0.0.1")));
        assertEquals("10.0.0.1", resolver.resolve(request("10.0.0.1", null)));
    }

    @Test
    void trustingWithoutProxiesRefusesToConstruct() {
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> new ClientIpResolver(true, List.of()));
        assertTrue(failure.getMessage().contains("trusted-proxies"));
    }
}
