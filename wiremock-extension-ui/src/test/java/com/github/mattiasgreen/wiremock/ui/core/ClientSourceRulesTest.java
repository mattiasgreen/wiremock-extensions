package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ClientSourceRulesTest {

    @Test
    @DisplayName("Detects loopback tokens and sanitizes host results")
    void shouldDetectLoopbackAndSanitizeHosts() {
        assertThat(ClientSourceRules.isLoopbackToken("127.0.0.1")).isTrue();
        assertThat(ClientSourceRules.isLoopbackToken("::1")).isTrue();
        assertThat(ClientSourceRules.isLoopbackToken("0:0:0:0:0:0:0:1")).isTrue();
        assertThat(ClientSourceRules.isLoopbackToken("LOCALHOST")).isTrue();
        assertThat(ClientSourceRules.isLoopbackToken("10.0.0.1")).isFalse();

        assertThat(ClientSourceRules.sanitizeHostResult("  billing-01.internal  "))
                .isEqualTo("billing-01.internal");
        assertThat(ClientSourceRules.sanitizeHostResult("<script>")).isEmpty();
        assertThat(ClientSourceRules.sanitizeHostResult(null)).isEmpty();

        assertThat(ClientSourceRules.normalizeDirectHostname("App-01.Corp.Internal"))
                .contains("app-01.corp.internal");
        assertThat(ClientSourceRules.normalizeDirectHostname("12345")).isEmpty();
    }

    @Test
    @DisplayName("Parses valid IPv4, IPv6, and IPv4-mapped IPv6 literals and rejects malformed inputs")
    void shouldParseIpLiteralsSafely() {
        assertThat(ClientSourceRules.parseIpLiteral("10.20.30.40"))
                .isPresent()
                .get()
                .isEqualTo(new byte[] {10, 20, 30, 40});
        assertThat(ClientSourceRules.parseIpLiteral("256.0.0.1")).isEmpty();
        assertThat(ClientSourceRules.parseIpLiteral("10.0.1")).isEmpty();

        assertThat(ClientSourceRules.parseIpLiteral("::1")).isPresent().get().isEqualTo(new byte[] {
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1
        });
        assertThat(ClientSourceRules.parseIpLiteral("::ffff:192.0.2.128"))
                .isPresent()
                .get()
                .isEqualTo(
                        new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, (byte) 192, 0, 2, (byte) 128
                        });

        // Previously caused ArrayIndexOutOfBoundsException when trailing IPv4 in IPv6 was invalid
        assertThat(ClientSourceRules.parseIpLiteral("::1.2.3.999")).isEmpty();
        assertThat(ClientSourceRules.parseIpLiteral("2001::db8::1")).isEmpty();
        assertThat(ClientSourceRules.parseIpLiteral("not-an-ip")).isEmpty();
        assertThat(ClientSourceRules.parseIpLiteral(null)).isEmpty();
    }
}
