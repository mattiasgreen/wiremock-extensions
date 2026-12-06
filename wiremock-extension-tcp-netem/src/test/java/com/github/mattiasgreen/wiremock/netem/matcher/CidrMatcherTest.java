package com.github.mattiasgreen.wiremock.netem.matcher;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class CidrMatcherTest {

    @Test
    @DisplayName("Matches exact IPv4 literals")
    void shouldMatchExactIpv4() {
        assertThat(CidrMatcher.matches("127.0.0.1", "127.0.0.1")).isTrue();
        assertThat(CidrMatcher.matches(" 127.0.0.1 ", " 127.0.0.1 ")).isTrue();
        assertThat(CidrMatcher.matches("127.0.0.1", "192.168.1.100")).isFalse();
        assertThat(CidrMatcher.matches("0.0.0.0", "0.0.0.0")).isTrue();
        assertThat(CidrMatcher.matches("255.255.255.255", "255.255.255.255")).isTrue();
    }

    @ParameterizedTest
    @DisplayName("Matches IPv4 CIDR blocks across byte and bit boundaries")
    @CsvSource({
        "192.168.1.42, 192.168.1.0/24, true",
        "192.168.1.42, 192.168.0.0/16, true",
        "192.168.1.42, 10.0.0.0/8, false",
        "127.0.0.1, 127.0.0.0/8, true",
        "192.168.1.42, 192.168.1.42/32, true",
        "192.168.1.43, 192.168.1.42/32, false",
        "192.168.1.42, 0.0.0.0/0, true",
        "10.0.0.127, 10.0.0.0/25, true",
        "10.0.0.128, 10.0.0.0/25, false",
        "172.16.31.255, 172.16.0.0/12, true",
        "172.32.0.1, 172.16.0.0/12, false"
    })
    void shouldMatchIpv4Cidr(String clientIp, String cidr, boolean expected) {
        assertThat(CidrMatcher.matches(clientIp, cidr)).isEqualTo(expected);
    }

    @ParameterizedTest
    @DisplayName("Matches IPv6 literals and CIDR blocks including compression and IPv4-mapped forms")
    @CsvSource({
        "::1, ::1, true",
        "::1, 0:0:0:0:0:0:0:1, true",
        "0:0:0:0:0:0:0:1, ::1, true",
        "2001:db8::1, 2001:0DB8:0000:0000:0000:0000:0000:0001, true",
        "2001:db8::1, 2001:db8::/32, true",
        "2001:db8:ffff::1, 2001:db8::/32, true",
        "2001:db9::1, 2001:db8::/32, false",
        "fe80::1%eth0, fe80::/10, true",
        "fe80::1, fe80::/10, true",
        "fec0::1, fe80::/10, false",
        "::ffff:192.168.1.10, ::ffff:192.168.1.0/120, true",
        "::ffff:192.168.2.10, ::ffff:192.168.1.0/120, false",
        "::, ::/0, true",
        "2001:db8::1, ::/0, true",
        "2001:db8::1, 2001:db8::1/128, true",
        "2001:db8::2, 2001:db8::1/128, false"
    })
    void shouldMatchIpv6AndCidr(String clientIp, String target, boolean expected) {
        assertThat(CidrMatcher.matches(clientIp, target)).isEqualTo(expected);
    }

    @Test
    @DisplayName("Does not cross-match IPv4 against IPv6")
    void shouldNotCrossMatchAddressFamilies() {
        assertThat(CidrMatcher.matches("127.0.0.1", "::1")).isFalse();
        assertThat(CidrMatcher.matches("127.0.0.1", "::/0")).isFalse();
        assertThat(CidrMatcher.matches("::1", "0.0.0.0/0")).isFalse();
    }

    @Test
    @DisplayName("Null or blank configured target matches all inputs")
    void shouldMatchAllWhenConfiguredBlank() {
        assertThat(CidrMatcher.matches("10.50.2.1", null)).isTrue();
        assertThat(CidrMatcher.matches("10.50.2.1", "")).isTrue();
        assertThat(CidrMatcher.matches("10.50.2.1", "   ")).isTrue();
        assertThat(CidrMatcher.matches((byte[]) null, null)).isTrue();
        assertThat(CidrMatcher.matches((byte[]) null, "")).isTrue();
    }

    @Test
    @DisplayName("Rejects null, blank, or wrong-length raw byte arrays when target is specified")
    void shouldRejectInvalidClientInputs() {
        assertThat(CidrMatcher.matches((String) null, "127.0.0.1")).isFalse();
        assertThat(CidrMatcher.matches("   ", "127.0.0.1")).isFalse();
        assertThat(CidrMatcher.matches("not-an-ip", "127.0.0.1")).isFalse();
        assertThat(CidrMatcher.matches((byte[]) null, "127.0.0.1")).isFalse();
        assertThat(CidrMatcher.matches(new byte[] {127, 0, 1}, "127.0.0.1")).isFalse();
    }

    @ParameterizedTest
    @DisplayName("Rejects malformed IP literals and invalid CIDR blocks gracefully")
    @ValueSource(
            strings = {
                "127.0.0.1/abc",
                "127.0.0.1/-1",
                "127.0.0.1/+24",
                "127.0.0.1/33",
                "127.0.0.1/24/8",
                "/24",
                "127.0.0.1/",
                "256.0.0.1",
                "127.0.0",
                "127.0.0.1.2",
                "127.0..1",
                "not-an-ip",
                ":::1",
                "1::2::3",
                "1:2:3:4:5:6:7::8",
                "1:2:3:4:5:6:7:8:9",
                "2001:db8::zzzz",
                "2001:db8::1/129",
                "::ffff:999.0.0.1"
            })
    void shouldRejectInvalidTargets(String invalidTarget) {
        assertThat(CidrMatcher.matches("127.0.0.1", invalidTarget)).isFalse();
        assertThat(CidrMatcher.matches("::1", invalidTarget)).isFalse();
    }

    @Test
    @DisplayName("parseIp returns expected byte lengths for valid literals and empty for invalid")
    void shouldParseIpBytes() {
        assertThat(CidrMatcher.parseIp("192.168.0.1")).isPresent().get().isEqualTo(new byte[] {
            (byte) 192, (byte) 168, 0, 1
        });
        assertThat(CidrMatcher.parseIp("::1")).isPresent().get().satisfies(b -> {
            assertThat(b).hasSize(16);
            assertThat(b[15]).isEqualTo((byte) 1);
        });
        assertThat(CidrMatcher.parseIp(null)).isEmpty();
        assertThat(CidrMatcher.parseIp("  ")).isEmpty();
        assertThat(CidrMatcher.parseIp("localhost")).isEmpty();
    }
}
