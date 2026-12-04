package com.xiaozhi.common.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 可信代理 IP 提取（最右侧非代理跳）与 IP 字面量校验。 */
class RequestContextUtilsTest {

    private static final List<String> PROXIES = List.of("10.0.0.0/8", "127.0.0.1");

    private static MockHttpServletRequest request(String remoteAddr, String forwardedFor) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (forwardedFor != null) {
            request.addHeader("X-Forwarded-For", forwardedFor);
        }
        return request;
    }

    @Test
    void ignoresProxyHeadersWhenUntrustedOrUnconfigured() {
        assertThat(RequestContextUtils.getTrustedClientIp(request("203.0.113.9", "1.1.1.1"), List.of())).isEqualTo("203.0.113.9");
        assertThat(RequestContextUtils.getTrustedClientIp(request("203.0.113.9", "1.1.1.1"), null)).isEqualTo("203.0.113.9");
        assertThat(RequestContextUtils.getTrustedClientIp(request("203.0.113.9", "1.1.1.1"), PROXIES)).isEqualTo("203.0.113.9");
        assertThat(RequestContextUtils.getTrustedClientIp(request("10.1.2.3", "8.8.8.8"), List.of("10.0.0.0/x"))).isEqualTo("10.1.2.3");
    }

    @Test
    void takesRightmostNonProxyHopAcrossHeadersAndIpv6() {
        assertThat(RequestContextUtils.getTrustedClientIp(request("10.1.2.3", "1.1.1.1, 8.8.8.8"), PROXIES)).isEqualTo("8.8.8.8");
        assertThat(RequestContextUtils.getTrustedClientIp(request("10.1.2.3", "8.8.8.8, 10.9.9.9"), PROXIES)).isEqualTo("8.8.8.8");

        MockHttpServletRequest multiHeader = new MockHttpServletRequest();
        multiHeader.setRemoteAddr("10.1.2.3");
        multiHeader.addHeader("X-Forwarded-For", "9.9.9.9");
        multiHeader.addHeader("X-Forwarded-For", "8.8.8.8");
        assertThat(RequestContextUtils.getTrustedClientIp(multiHeader, PROXIES)).isEqualTo("8.8.8.8");

        assertThat(RequestContextUtils.getTrustedClientIp(request("0:0:0:0:0:0:0:1", "8.8.8.8"), List.of("::1"))).isEqualTo("8.8.8.8");
        assertThat(RequestContextUtils.getTrustedClientIp(request("::ffff:10.1.2.3", "8.8.8.8"), PROXIES)).isEqualTo("8.8.8.8");
    }

    @Test
    void fallsBackToRemoteAddrOnBadForwardedForAndValidatesLiterals() {
        assertThat(RequestContextUtils.getTrustedClientIp(request("10.1.2.3", null), PROXIES)).isEqualTo("10.1.2.3");
        assertThat(RequestContextUtils.getTrustedClientIp(request("10.1.2.3", "8.8.8.8, evil"), PROXIES)).isEqualTo("10.1.2.3");
        assertThat(RequestContextUtils.getTrustedClientIp(request("10.1.2.3", "10.0.0.5"), PROXIES)).isEqualTo("10.1.2.3");

        assertThat(RequestContextUtils.isIpLiteral("1.2.3.4")).isTrue();
        assertThat(RequestContextUtils.isIpLiteral("2001:db8::ff00:42:8329")).isTrue();
        assertThat(RequestContextUtils.isIpLiteral("256.1.1.1")).isFalse();
        assertThat(RequestContextUtils.isIpLiteral("evil.com")).isFalse();
        assertThat(RequestContextUtils.isIpLiteral(null)).isFalse();
    }
}
