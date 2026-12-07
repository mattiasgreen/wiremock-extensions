package com.github.mattiasgreen.wiremock.async.destination;

import com.github.mattiasgreen.wiremock.async.kafka.KafkaProduceRecord;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaWireSink;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * {@link DestinationProvider} adapter backed by an in-process {@link KafkaWireSink}.
 *
 * <p>Exposes stable monotonic {@link KafkaProduceRecord#recordId()} identifiers when peeking
 * records so subsequent delete operations by returned ID succeed reliably.
 *
 * <p><b>Note:</b> This is Beta functionality subject to evolution.
 */
public final class KafkaWireSinkDestinationAdapter implements DestinationProvider {

    private static final String PROTOCOL = "kafka";

    private final Supplier<KafkaWireSink> sinkSupplier;

    public KafkaWireSinkDestinationAdapter(Supplier<KafkaWireSink> sinkSupplier) {
        this.sinkSupplier = Objects.requireNonNull(sinkSupplier, "sinkSupplier must not be null");
    }

    @Override
    public String getProtocol() {
        return PROTOCOL;
    }

    @Override
    public List<AsyncDestination> listDestinations() {
        KafkaWireSink sink = sinkSupplier.get();
        if (sink == null) {
            return Collections.emptyList();
        }
        Map<String, Integer> topicCounts = countTopics(sink.getStagedRecords());
        List<AsyncDestination> result = new ArrayList<>(topicCounts.size());
        for (Map.Entry<String, Integer> entry : topicCounts.entrySet()) {
            result.add(new AsyncDestination(
                    "kafka:" + entry.getKey(),
                    PROTOCOL,
                    entry.getKey(),
                    "local-kafka-sink",
                    entry.getValue(),
                    Map.of("partitions", 1, "type", "TOPIC")));
        }
        return Collections.unmodifiableList(result);
    }

    private static Map<String, Integer> countTopics(List<KafkaProduceRecord> records) {
        Map<String, Integer> topicCounts = new LinkedHashMap<>();
        for (KafkaProduceRecord r : records) {
            topicCounts.put(r.topic(), topicCounts.getOrDefault(r.topic(), 0) + 1);
        }
        return topicCounts;
    }

    @Override
    public List<AsyncMessage> peekMessages(String destination, int limit) {
        KafkaWireSink sink = sinkSupplier.get();
        if (sink == null || isBlank(destination)) {
            return Collections.emptyList();
        }
        List<AsyncMessage> result = new ArrayList<>();
        for (KafkaProduceRecord record : sink.getStagedRecords()) {
            if (!record.topic().equals(destination)) {
                continue;
            }
            result.add(toAsyncMessage(destination, record));
            if (limit > 0 && result.size() >= limit) {
                break;
            }
        }
        return Collections.unmodifiableList(result);
    }

    private static AsyncMessage toAsyncMessage(String destination, KafkaProduceRecord record) {
        Map<String, String> headers = record.headers();
        Instant ts = record.timestamp() > 0 ? Instant.ofEpochMilli(record.timestamp()) : Instant.now();
        return AsyncMessage.builder()
                .id(record.recordId())
                .protocol(PROTOCOL)
                .destination(destination)
                .key(record.key())
                .correlationId(headers.getOrDefault("x-correlation-id", ""))
                .replyTo(headers.getOrDefault("x-reply-to", ""))
                .payload(record.value())
                .headers(headers)
                .timestamp(ts)
                .partition(record.partition())
                .offset(record.offset())
                .build();
    }

    @Override
    public boolean deleteMessage(String destination, String messageId) {
        KafkaWireSink sink = sinkSupplier.get();
        if (sink == null || isBlank(destination) || isBlank(messageId)) {
            return false;
        }
        return sink.deleteStagedRecord(destination, messageId);
    }

    @Override
    public void purgeDestination(String destination) {
        KafkaWireSink sink = sinkSupplier.get();
        if (sink != null && !isBlank(destination)) {
            sink.purgeTopic(destination);
        }
    }

    @Override
    public boolean publishMessage(String destination, AsyncMessage message) {
        KafkaWireSink sink = sinkSupplier.get();
        if (sink == null || isBlank(destination) || message == null) {
            return false;
        }
        Map<String, String> headers = buildStagedHeaders(message);
        int partition = message.partition() != null ? message.partition() : 0;
        long timestamp = message.timestamp() != null ? message.timestamp().toEpochMilli() : System.currentTimeMillis();
        sink.stageRecord(new KafkaProduceRecord(
                destination, partition, message.key(), message.payload(), headers, 0L, timestamp));
        return true;
    }

    private static Map<String, String> buildStagedHeaders(AsyncMessage message) {
        Map<String, String> headers = new LinkedHashMap<>(message.headers());
        putIfPresent(headers, "x-async-message-id", message.id());
        putIfPresent(headers, "x-correlation-id", message.correlationId());
        putIfPresent(headers, "x-reply-to", message.replyTo());
        return headers;
    }

    private static void putIfPresent(Map<String, String> headers, String key, String value) {
        if (!isBlank(value)) {
            headers.putIfAbsent(key, value);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
