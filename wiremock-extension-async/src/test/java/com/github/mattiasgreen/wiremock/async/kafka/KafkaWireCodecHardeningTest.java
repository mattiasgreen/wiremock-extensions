package com.github.mattiasgreen.wiremock.async.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.record.MemoryRecords;
import org.apache.kafka.common.record.Record;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KafkaWireCodecHardeningTest {

    @Test
    @DisplayName(
            "buildMemoryRecords handles multi-byte UTF-8 keys/values and >128B headers without BufferOverflowException")
    void shouldEncodeMultiByteUtf8AndLargeHeadersWithoutOverflow() {
        String utf8Key = "nyckel-\u00e5\u00e4\u00f6-\u65e5\u672c\u8a9e-\uD83D\uDE80";
        String utf8Value = "{\"msg\":\"H\u00e4lsningar fr\u00e5n G\u00f6teborg \uD83C\uDF89 "
                + "\u4e2d\u6587\u6d4b\u8bd5".repeat(20)
                + "\"}";
        Map<String, String> largeHeaders = new LinkedHashMap<>();
        largeHeaders.put("x-large-trace-context", "trace-value-\u00e5\u00e4\u00f6-".repeat(40));
        largeHeaders.put("x-correlation-id", "corr-utf8-\uD83D\uDD25-".repeat(15));
        largeHeaders.put("x-extra-metadata", "payload-meta-".repeat(50));

        KafkaProduceRecord produceRecord =
                new KafkaProduceRecord("orders.utf8", 0, utf8Key, utf8Value, largeHeaders, 42L, 1_700_000_000_000L);

        MemoryRecords memoryRecords = KafkaWireCodec.buildMemoryRecords(List.of(produceRecord));

        List<Record> decoded = new java.util.ArrayList<>();
        memoryRecords.records().forEach(decoded::add);
        assertThat(decoded).hasSize(1);

        Record first = decoded.get(0);
        assertThat(first.offset()).isEqualTo(42L);
        assertThat(StandardCharsets.UTF_8.decode(first.key()).toString()).isEqualTo(utf8Key);
        assertThat(StandardCharsets.UTF_8.decode(first.value()).toString()).isEqualTo(utf8Value);

        Map<String, String> decodedHeaders = new LinkedHashMap<>();
        for (Header h : first.headers()) {
            decodedHeaders.put(h.key(), new String(h.value(), StandardCharsets.UTF_8));
        }
        assertThat(decodedHeaders).containsExactlyInAnyOrderEntriesOf(largeHeaders);
    }

    @Test
    @DisplayName("KafkaTopicLogCoordinator.deleteRecord(topic, null) is a safe no-op and never wipes the topic")
    void shouldTreatNullDeleteKeyAsSafeNoOp() {
        KafkaTopicLogCoordinator coordinator = new KafkaTopicLogCoordinator();
        coordinator.append("payments.events", 0, "k1", "{\"id\":1}", Map.of(), 1000L);
        coordinator.append("payments.events", 0, "k2", "{\"id\":2}", Map.of(), 2000L);

        boolean deleted = coordinator.deleteRecord("payments.events", null);

        assertThat(deleted).isFalse();
        assertThat(coordinator.getAllRecords()).hasSize(2);
    }
}
