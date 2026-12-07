package com.github.mattiasgreen.wiremock.journal.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class StoredPayloadTest {

    @Test
    void factoriesConstructExactVariants() {
        assertThat(StoredPayload.fromRaw(new byte[0])).isInstanceOf(StoredPayload.Empty.class);

        byte[] data = "hello".getBytes(StandardCharsets.UTF_8);
        StoredPayload raw = StoredPayload.fromRaw(data);
        assertThat(raw).isInstanceOf(StoredPayload.Raw.class);
        assertThat(raw.originalSize()).isEqualTo(5);
        assertThat(raw.storedSize()).isEqualTo(5);
        assertThat(raw.usesDictionary()).isFalse();

        StoredPayload baseline = StoredPayload.fromBaseline(data, 20);
        assertThat(baseline).isInstanceOf(StoredPayload.ZstdBaseline.class);
        assertThat(baseline.originalSize()).isEqualTo(20);
        assertThat(baseline.storedSize()).isEqualTo(5);
        assertThat(baseline.usesDictionary()).isFalse();

        StoredPayload dict = StoredPayload.fromDictionary(data, 20, "stub:123");
        assertThat(dict).isInstanceOf(StoredPayload.ZstdDictionary.class);
        assertThat(dict.originalSize()).isEqualTo(20);
        assertThat(dict.storedSize()).isEqualTo(5);
        assertThat(dict.usesDictionary()).isTrue();

        assertThat(StoredPayload.fromBaseline(new byte[0], 10)).isInstanceOf(StoredPayload.Empty.class);
        assertThat(StoredPayload.fromDictionary(data, 0, "stub:123")).isInstanceOf(StoredPayload.Empty.class);
    }

    @Test
    void rejectsIllegalPayloadStatesAtConstruction() {
        byte[] nonEmpty = new byte[] {1, 2, 3};
        assertThatThrownBy(() -> new StoredPayload.Raw(new byte[0])).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StoredPayload.ZstdBaseline(new byte[0], 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StoredPayload.ZstdBaseline(nonEmpty, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StoredPayload.ZstdDictionary(nonEmpty, 10, "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new StoredPayload.CompressionMode.DictionaryBacked(""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void planRecompactionSkipsWhenDisabledMissingDictOrAlreadyUpgraded() {
        StoredPayload.CompressionMode baseline = new StoredPayload.CompressionMode.Baseline();
        StoredPayload.CompressionMode dictSame = new StoredPayload.CompressionMode.DictionaryBacked("stub:a");

        assertThat(StoredPayload.planRecompaction(baseline, "stub:a", "stub:a", false, true))
                .isInstanceOf(StoredPayload.RecompactionPlan.Skip.class);
        assertThat(StoredPayload.planRecompaction(baseline, "stub:a", "stub:a", true, false))
                .isInstanceOf(StoredPayload.RecompactionPlan.Skip.class);
        assertThat(StoredPayload.planRecompaction(dictSame, "stub:a", "stub:a", true, true))
                .isInstanceOf(StoredPayload.RecompactionPlan.Skip.class);

        assertThat(StoredPayload.planRecompaction(baseline, "stub:a", "stub:a", true, true))
                .isEqualTo(new StoredPayload.RecompactionPlan.Upgrade("stub:a"));
        assertThat(StoredPayload.planRecompaction(dictSame, "stub:a", "stub:b", true, true))
                .isEqualTo(new StoredPayload.RecompactionPlan.Upgrade("stub:b"));
    }
}
