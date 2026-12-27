package com.github.mattiasgreen.wiremock.netem.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NetEmPresetTest {

    @ParameterizedTest
    @CsvSource({
        "3G_MOBILE, 2",
        "MOBILE_3G, 2",
        "3g, 2",
        "FLAKY_WIFI, 2",
        "wifi, 2",
        "BLACK_HOLE, 1",
        "timeout, 1",
        "CHAOS_MONKEY, 3",
        "chaos, 3"
    })
    void resolvesAllPresetAliases(String alias, int expectedToxicCount) {
        List<NetEmToxicConfig> toxics = NetEmPreset.getPresetToxics(" " + alias + " ");
        assertThat(toxics).hasSize(expectedToxicCount);
    }

    @Test
    void returnsEmptyListForNullPreset() {
        assertThat(NetEmPreset.getPresetToxics(null)).isEmpty();
    }

    @Test
    void throwsOnUnknownPreset() {
        assertThatThrownBy(() -> NetEmPreset.getPresetToxics("UNKNOWN_PRESET"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown preset");
    }
}
