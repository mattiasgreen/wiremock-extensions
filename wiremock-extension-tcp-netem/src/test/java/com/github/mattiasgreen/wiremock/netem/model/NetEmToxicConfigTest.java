package com.github.mattiasgreen.wiremock.netem.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicConfig.StreamPattern;
import com.github.mattiasgreen.wiremock.netem.model.NetEmToxicConfig.ToxicityRate;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NetEmToxicConfigTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("Resolves StreamPattern ADT variants for Any, Ascii, and Hex")
    void shouldResolveStreamPatternVariants() {
        NetEmToxicConfig any =
                NetEmToxicConfig.builder("t1", NetEmToxicType.LATENCY).build();
        assertThat(any.getStreamPattern()).isInstanceOf(StreamPattern.Any.class);

        NetEmToxicConfig ascii = NetEmToxicConfig.builder("t2", NetEmToxicType.LATENCY)
                .pattern("order-42")
                .build();
        assertThat(ascii.getStreamPattern()).isEqualTo(new StreamPattern.Ascii("order-42"));

        NetEmToxicConfig hex = NetEmToxicConfig.builder("t3", NetEmToxicType.RESET_PEER)
                .pattern("CA 50 00 01")
                .patternType("HEX")
                .build();
        assertThat(hex.getStreamPattern()).isEqualTo(new StreamPattern.Hex(new byte[] {(byte) 0xCA, 0x50, 0x00, 0x01}));
    }

    @Test
    @DisplayName("Validates ToxicityRate bounds [0.0, 1.0]")
    void shouldValidateToxicityRateBounds() {
        assertThat(new ToxicityRate(0.0)).isEqualTo(ToxicityRate.NEVER);
        assertThat(new ToxicityRate(1.0)).isEqualTo(ToxicityRate.ALWAYS);
        assertThat(new ToxicityRate(0.5).value()).isEqualTo(0.5);

        assertThatThrownBy(() -> new ToxicityRate(-0.01)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ToxicityRate(1.01)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ToxicityRate(Double.NaN)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Preserves Toxiproxy v2 JSON round-trip without exposing internal ADT fields")
    void shouldPreserveToxiproxyJsonCompatibility() throws Exception {
        NetEmToxicConfig original = NetEmToxicConfig.builder("slow_downstream", NetEmToxicType.LATENCY).stream(
                        NetEmStreamDirection.DOWNSTREAM)
                .toxicity(0.75)
                .pattern("tenant-a")
                .clientIp("127.0.0.1")
                .attributes(Map.of("latency", 250))
                .build();

        String json = MAPPER.writeValueAsString(original);
        assertThat(json).doesNotContain("streamPattern");
        assertThat(json).doesNotContain("toxicityRate");

        NetEmToxicConfig restored = MAPPER.readValue(json, NetEmToxicConfig.class);
        assertThat(restored.getName()).isEqualTo("slow_downstream");
        assertThat(restored.getType()).isEqualTo(NetEmToxicType.LATENCY);
        assertThat(restored.getToxicity()).isEqualTo(0.75);
        assertThat(restored.getStreamPattern()).isEqualTo(new StreamPattern.Ascii("tenant-a"));
        assertThat(restored.getClientIp()).isEqualTo("127.0.0.1");
        assertThat(restored.getLongAttribute("latency", 0L)).isEqualTo(250L);
    }
}
