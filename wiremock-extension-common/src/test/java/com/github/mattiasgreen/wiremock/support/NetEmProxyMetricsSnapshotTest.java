package com.github.mattiasgreen.wiremock.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class NetEmProxyMetricsSnapshotTest {

    @Test
    @DisplayName("Normalizes null name to empty string and clamps negative counters to zero")
    void normalizesNullNameAndClampsNegativeCounters() {
        Map<String, Long> rawToxics = new HashMap<>();
        rawToxics.put("latency", 5L);
        rawToxics.put("negative", -3L);
        rawToxics.put("nullVal", null);
        rawToxics.put(null, 99L);

        NetEmProxyMetricsSnapshot snapshot = new NetEmProxyMetricsSnapshot(null, -1, -2, -3, rawToxics, -4, -5, -6, -7);

        assertThat(snapshot.name()).isEmpty();
        assertThat(snapshot.activeConnections()).isZero();
        assertThat(snapshot.normalTransfers()).isZero();
        assertThat(snapshot.impairedTransfers()).isZero();
        assertThat(snapshot.bytesUpstreamNormal()).isZero();
        assertThat(snapshot.bytesDownstreamNormal()).isZero();
        assertThat(snapshot.bytesUpstreamImpaired()).isZero();
        assertThat(snapshot.bytesDownstreamImpaired()).isZero();
        assertThat(snapshot.toxicCounters())
                .containsEntry("latency", 5L)
                .containsEntry("negative", 0L)
                .containsEntry("nullVal", 0L)
                .hasSize(3);
    }

    @Test
    @DisplayName("Defaults null toxicCounters map to empty immutable map")
    void defaultsNullToxicCountersToEmptyMap() {
        NetEmProxyMetricsSnapshot snapshot =
                new NetEmProxyMetricsSnapshot("db-proxy", 2, 10, 1, null, 100, 200, 30, 40);

        assertThat(snapshot.name()).isEqualTo("db-proxy");
        assertThat(snapshot.activeConnections()).isEqualTo(2);
        assertThat(snapshot.toxicCounters()).isEmpty();
    }
}
