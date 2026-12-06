package com.github.mattiasgreen.wiremock.ui.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class BuildProvenanceTest {

    @Test
    void parsesPropertiesAndBuildsImmutableMap() {
        Properties props = new Properties();
        props.setProperty("version", "1.5.1");
        props.setProperty("commit", "abc1234");
        props.setProperty("branch", "main");
        props.setProperty("buildTimestamp", "2026-12-06T04:00:00Z");

        BuildProvenance provenance = BuildProvenance.fromProperties(props, "21.0.6", "Linux");

        assertThat(provenance.version()).isEqualTo("1.5.1");
        assertThat(provenance.commit()).isEqualTo("abc1234");
        assertThat(provenance.branch()).isEqualTo("main");
        assertThat(provenance.buildTimestamp()).isEqualTo("2026-12-06T04:00:00Z");
        assertThat(provenance.javaVersion()).isEqualTo("21.0.6");
        assertThat(provenance.osName()).isEqualTo("Linux");
        assertThat(provenance.displayBadge()).isEqualTo("v1.5.1 · abc1234");

        Map<String, String> map = provenance.toMap();
        assertThat(map)
                .containsEntry("version", "1.5.1")
                .containsEntry("commit", "abc1234")
                .containsEntry("buildTimestamp", "2026-12-06T04:00:00Z")
                .containsEntry("javaVersion", "21.0.6")
                .containsEntry("osName", "Linux");
    }

    @Test
    void normalizesBlankAndMissingFieldsToUnknown() {
        BuildProvenance provenance = BuildProvenance.fromProperties(null, "  ", null);

        assertThat(provenance.version()).isEqualTo(BuildProvenance.UNKNOWN);
        assertThat(provenance.commit()).isEqualTo(BuildProvenance.UNKNOWN);
        assertThat(provenance.branch()).isEqualTo(BuildProvenance.UNKNOWN);
        assertThat(provenance.buildTimestamp()).isEqualTo(BuildProvenance.UNKNOWN);
        assertThat(provenance.javaVersion()).isEqualTo(BuildProvenance.UNKNOWN);
        assertThat(provenance.osName()).isEqualTo(BuildProvenance.UNKNOWN);
        assertThat(provenance.displayBadge()).isEqualTo("vunknown");
    }
}
