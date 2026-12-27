package com.github.mattiasgreen.wiremock.common.traffic;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TrafficRulesTest {

    @Test
    @DisplayName("TrafficProtocol.parse maps all known protocols and bounds arbitrary inputs to UNKNOWN")
    void trafficProtocolParseBoundsArbitraryInputs() {
        assertThat(TrafficProtocol.parse("HTTP")).isEqualTo(TrafficProtocol.HTTP);
        assertThat(TrafficProtocol.parse(" casual ")).isEqualTo(TrafficProtocol.CASUAL);
        assertThat(TrafficProtocol.parse("kafka")).isEqualTo(TrafficProtocol.KAFKA);
        assertThat(TrafficProtocol.parse("AMQP")).isEqualTo(TrafficProtocol.AMQP);
        assertThat(TrafficProtocol.parse("ibmmq")).isEqualTo(TrafficProtocol.IBMMQ);
        assertThat(TrafficProtocol.parse("in-memory")).isEqualTo(TrafficProtocol.IN_MEMORY);
        assertThat(TrafficProtocol.parse("in_memory")).isEqualTo(TrafficProtocol.IN_MEMORY);
        assertThat(TrafficProtocol.parse("inmemory")).isEqualTo(TrafficProtocol.IN_MEMORY);
        assertThat(TrafficProtocol.parse("async")).isEqualTo(TrafficProtocol.ASYNC);
        assertThat(TrafficProtocol.parse("gRPC")).isEqualTo(TrafficProtocol.GRPC);

        assertThat(TrafficProtocol.parse("")).isEqualTo(TrafficProtocol.UNKNOWN);
        assertThat(TrafficProtocol.parse("   ")).isEqualTo(TrafficProtocol.UNKNOWN);
        assertThat(TrafficProtocol.parse("spoofed-cardinality-bomb-12345")).isEqualTo(TrafficProtocol.UNKNOWN);
        assertThat(TrafficProtocol.IN_MEMORY.wireLabel()).isEqualTo("in-memory");
        assertThat(TrafficProtocol.UNKNOWN.wireLabel()).isEqualTo("unknown");
    }

    @Test
    @DisplayName(
            "TrafficRules.detectProtocol bounds arbitrary headers while detectProtocolLabel sanitizes unsafe input")
    void detectProtocolAndLabelBehavior() {
        TrafficRules.ProtocolSignals customExplicit =
                new TrafficRules.ProtocolSignals("  CustomProto  ", "/api", false, false, "", "", "", false);
        assertThat(TrafficRules.detectProtocol(customExplicit)).isEqualTo(TrafficProtocol.UNKNOWN);
        assertThat(TrafficRules.detectProtocolLabel(customExplicit)).isEqualTo("customproto");

        TrafficRules.ProtocolSignals maliciousExplicit =
                new TrafficRules.ProtocolSignals("evil\r\nheader", "/api", false, false, "", "", "", false);
        assertThat(TrafficRules.detectProtocol(maliciousExplicit)).isEqualTo(TrafficProtocol.UNKNOWN);
        assertThat(TrafficRules.detectProtocolLabel(maliciousExplicit)).isEqualTo("unknown");

        TrafficRules.ProtocolSignals asyncInMemory = new TrafficRules.ProtocolSignals(
                "", "/__async/in-memory/topic", false, true, "in_memory", "", "", false);
        assertThat(TrafficRules.detectProtocol(asyncInMemory)).isEqualTo(TrafficProtocol.IN_MEMORY);
        assertThat(TrafficRules.detectProtocolLabel(asyncInMemory)).isEqualTo("in-memory");

        TrafficRules.ProtocolSignals grpcSignal = new TrafficRules.ProtocolSignals(
                "", "/svc/call", false, false, "", "", "application/grpc+proto", false);
        assertThat(TrafficRules.detectProtocol(grpcSignal)).isEqualTo(TrafficProtocol.GRPC);

        TrafficRules.ProtocolSignals httpSignal =
                new TrafficRules.ProtocolSignals("", "/hello", false, false, "", "", "application/json", false);
        assertThat(TrafficRules.detectProtocol(httpSignal)).isEqualTo(TrafficProtocol.HTTP);
    }

    @Test
    @DisplayName("TrafficRules normalizes source tokens and selects client IP by precedence")
    void normalizesSourceTokensAndSelectsClientIp() {
        assertThat(TrafficRules.normalizeSourceToken("")).isEmpty();
        assertThat(TrafficRules.normalizeSourceToken("unknown")).isEmpty();
        assertThat(TrafficRules.normalizeSourceToken("[::1]:8080")).isEqualTo("::1");
        assertThat(TrafficRules.normalizeSourceToken("[unclosed")).isEmpty();
        assertThat(TrafficRules.normalizeSourceToken("192.168.0.5:443")).isEqualTo("192.168.0.5");
        assertThat(TrafficRules.normalizeSourceToken("fe80::1%eth0")).isEqualTo("fe80::1");
        assertThat(TrafficRules.normalizeSourceToken("0:0:0:0:0:0:0:1")).isEqualTo("::1");
        assertThat(TrafficRules.normalizeSourceToken("bad host\r\n")).isEmpty();

        assertThat(TrafficRules.selectClientIp("203.0.113.5:1234, 10.0.0.2", "198.51.100.7", "10.0.0.1"))
                .isEqualTo("203.0.113.5");
        assertThat(TrafficRules.selectClientIp("unknown", "198.51.100.7", "10.0.0.1"))
                .isEqualTo("198.51.100.7");
        assertThat(TrafficRules.selectClientIp("", "", "0:0:0:0:0:0:0:1")).isEqualTo("::1");
    }

    @Test
    @DisplayName("TrafficRules classifies traffic types and journal verdicts")
    void classifiesTrafficTypesAndJournalVerdicts() {
        assertThat(TrafficRules.classifyTrafficType(true, true, true)).isEqualTo(TrafficType.FAULT);
        assertThat(TrafficRules.classifyTrafficType(false, true, true)).isEqualTo(TrafficType.PROXIED);
        assertThat(TrafficRules.classifyTrafficType(false, false, true)).isEqualTo(TrafficType.STUBBED);
        assertThat(TrafficRules.classifyTrafficType(false, false, false)).isEqualTo(TrafficType.UNMATCHED);

        assertThat(TrafficType.FAULT.wireLabel()).isEqualTo("fault");
        assertThat(TrafficType.PROXIED.wireLabel()).isEqualTo("proxied");
        assertThat(TrafficType.STUBBED.wireLabel()).isEqualTo("stubbed");
        assertThat(TrafficType.UNMATCHED.wireLabel()).isEqualTo("unmatched");

        assertThat(TrafficRules.classifyJournalVerdict(true, false)).isEqualTo("unmatched");
        assertThat(TrafficRules.classifyJournalVerdict(true, true)).isEqualTo("proxied");
        assertThat(TrafficRules.classifyJournalVerdict(false, true)).isEqualTo("stub");
    }
}
