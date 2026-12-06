package com.github.mattiasgreen.wiremock.netem.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.Socket;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SourceIpMatcherTest {

    @Test
    @DisplayName("Matches exact IPv4 address")
    void shouldMatchExactIp() throws Exception {
        InetAddress localhost = InetAddress.getByName("127.0.0.1");
        assertThat(SourceIpMatcher.matches(localhost, "127.0.0.1")).isTrue();
        assertThat(SourceIpMatcher.matches(localhost, "192.168.1.100")).isFalse();
    }

    @Test
    @DisplayName("Matches IPv4 CIDR blocks")
    void shouldMatchCidrBlocks() throws Exception {
        InetAddress clientInSubnet = InetAddress.getByName("192.168.1.42");
        assertThat(SourceIpMatcher.matches(clientInSubnet, "192.168.1.0/24")).isTrue();
        assertThat(SourceIpMatcher.matches(clientInSubnet, "192.168.0.0/16")).isTrue();
        assertThat(SourceIpMatcher.matches(clientInSubnet, "10.0.0.0/8")).isFalse();

        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        assertThat(SourceIpMatcher.matches(loopback, "127.0.0.0/8")).isTrue();
    }

    @Test
    @DisplayName("Matches IPv6 addresses and CIDR blocks")
    void shouldMatchIpv6AndCidr() throws Exception {
        InetAddress ipv6 = InetAddress.getByName("2001:db8::42");
        assertThat(SourceIpMatcher.matches(ipv6, "2001:db8::42")).isTrue();
        assertThat(SourceIpMatcher.matches(ipv6, "2001:0db8:0000:0000:0000:0000:0000:0042"))
                .isTrue();
        assertThat(SourceIpMatcher.matches(ipv6, "2001:db8::/32")).isTrue();
        assertThat(SourceIpMatcher.matches(ipv6, "2001:db9::/32")).isFalse();
    }

    @Test
    @DisplayName("Null or blank configured IP matches all addresses and null socket")
    void shouldMatchAllWhenNullOrBlank() throws Exception {
        InetAddress addr = InetAddress.getByName("10.50.2.1");
        assertThat(SourceIpMatcher.matches(addr, null)).isTrue();
        assertThat(SourceIpMatcher.matches(addr, "")).isTrue();
        assertThat(SourceIpMatcher.matches(addr, "   ")).isTrue();
        assertThat(SourceIpMatcher.matches((Socket) null, null)).isTrue();
        assertThat(SourceIpMatcher.matches((Socket) null, "   ")).isTrue();
        assertThat(SourceIpMatcher.matches((Socket) null, "127.0.0.1")).isFalse();
        assertThat(SourceIpMatcher.matches((InetAddress) null, "127.0.0.1")).isFalse();
    }

    @Test
    @DisplayName("Handles invalid CIDR gracefully")
    void shouldHandleInvalidCidrGracefully() throws Exception {
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        assertThat(SourceIpMatcher.matches(addr, "127.0.0.1/abc")).isFalse();
        assertThat(SourceIpMatcher.matches(addr, "not-an-ip")).isFalse();
    }
}
