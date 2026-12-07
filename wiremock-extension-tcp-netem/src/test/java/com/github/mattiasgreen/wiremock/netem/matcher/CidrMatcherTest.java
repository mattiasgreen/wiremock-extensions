package com.github.mattiasgreen.wiremock.netem.matcher;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CidrMatcherTest {

    @Test
    @DisplayName("Matches exact IPv4 literals and raw bytes")
    void shouldMatchExactIpv4() {
        byte[] localhost = new byte[] {127, 0, 0, 1};
        assertThat(CidrMatcher.matches(localhost, "127.0.0.1")).isTrue();
        assertThat(CidrMatcher.matches(localhost, " 127.0.0.1 ")).isTrue();
        assertThat(CidrMatcher.matches(localhost, "127.0.0.2")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.42", "192.168.1.42")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.42", "192.168.1.43")).isFalse();
    }

    @Test
    @DisplayName("Matches IPv4 CIDR blocks across byte and bit boundaries")
    void shouldMatchIpv4Cidr() {
        assertThat(CidrMatcher.matchesLiteral("192.168.1.42", "192.168.1.0/24")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.42", "192.168.0.0/16")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.42", "10.0.0.0/8")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.127", "192.168.1.0/25"))
                .isTrue();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.128", "192.168.1.0/25"))
                .isFalse();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.42", "0.0.0.0/0")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.42", "192.168.1.42/32"))
                .isTrue();
        assertThat(CidrMatcher.matchesLiteral("192.168.1.43", "192.168.1.42/32"))
                .isFalse();
    }

    @Test
    @DisplayName("Matches IPv6 compressed, full, uppercase, zone-scoped, and embedded IPv4 literals")
    void shouldMatchIpv6ExactAndCidr() {
        assertThat(CidrMatcher.matchesLiteral("::1", "0:0:0:0:0:0:0:1")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("2001:DB8::1", "2001:db8::/32")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("2001:db8:abcd:0012::1", "2001:db8:abcd::/48"))
                .isTrue();
        assertThat(CidrMatcher.matchesLiteral("2001:db9::1", "2001:db8::/32")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("fe80::1%eth0", "fe80::/10")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("::", "::/0")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("::ffff:192.0.2.128", "::ffff:192.0.2.0/120"))
                .isTrue();
        assertThat(CidrMatcher.matchesLiteral("::ffff:192.0.3.1", "::ffff:192.0.2.0/120"))
                .isFalse();
    }

    @Test
    @DisplayName("Rejects mismatched IPv4/IPv6 families and invalid byte lengths")
    void shouldRejectMismatchedFamilies() {
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "::1")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "::/0")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("::1", "0.0.0.0/0")).isFalse();
        assertThat(CidrMatcher.matches(new byte[] {1, 2, 3}, "1.2.3.4")).isFalse();
    }

    @Test
    @DisplayName("Blank configured pattern matches all addresses")
    void shouldMatchAllWhenBlank() {
        assertThat(CidrMatcher.matchesLiteral("10.50.2.1", "")).isTrue();
        assertThat(CidrMatcher.matchesLiteral("10.50.2.1", "   ")).isTrue();
        assertThat(CidrMatcher.matches(new byte[] {127, 0, 0, 1}, "")).isTrue();
    }

    @Test
    @DisplayName("Rejects malformed literals and invalid CIDR prefixes gracefully")
    void shouldRejectMalformedInputs() {
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "127.0.0.1/abc")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "127.0.0.1/33")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "127.0.0.1/-1")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "127.0.0.1/8/8")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "not-an-ip")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "256.0.0.1")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("127.0.0.1", "1.2.3.")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("not-an-ip", "127.0.0.1")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("::1", "::1/129")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("::1", "1::2::3")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("::1", ":::")).isFalse();
        assertThat(CidrMatcher.matchesLiteral("::1", "1:2:3:4:5:6:7:8:9")).isFalse();
    }
}
