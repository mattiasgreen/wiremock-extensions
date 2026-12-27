package com.github.mattiasgreen.wiremock.netem.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.mattiasgreen.wiremock.netem.core.HostPortParser.HostPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class HostPortParserTest {

    @Test
    void parsesIpv4AndHostnameUpstream() {
        assertThat(HostPortParser.parseUpstream("127.0.0.1:8080")).isEqualTo(new HostPort("127.0.0.1", 8080));
        assertThat(HostPortParser.parseUpstream("backend.internal:443"))
                .isEqualTo(new HostPort("backend.internal", 443));
    }

    @Test
    void parsesBracketedIpv6Upstream() {
        assertThat(HostPortParser.parseUpstream("[::1]:8080")).isEqualTo(new HostPort("::1", 8080));
        assertThat(HostPortParser.parseUpstream("[2001:db8::1]:9443")).isEqualTo(new HostPort("2001:db8::1", 9443));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(
            strings = {
                "   ",
                "localhost",
                ":8080",
                "127.0.0.1:",
                "127.0.0.1:abc",
                "127.0.0.1:0",
                "127.0.0.1:70000",
                "::1:8080",
                "[::1]",
                "[]:8080",
                "[::1]:notaport"
            })
    void rejectsInvalidUpstreamAddresses(String raw) {
        assertThatThrownBy(() -> HostPortParser.parseUpstream(raw)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesListenPortsIncludingEphemeralAndIpv6() {
        assertThat(HostPortParser.parseListenPort("0")).isEqualTo(0);
        assertThat(HostPortParser.parseListenPort("127.0.0.1:0")).isEqualTo(0);
        assertThat(HostPortParser.parseListenPort(":8081")).isEqualTo(8081);
        assertThat(HostPortParser.parseListenPort("[::1]:9090")).isEqualTo(9090);
    }
}
