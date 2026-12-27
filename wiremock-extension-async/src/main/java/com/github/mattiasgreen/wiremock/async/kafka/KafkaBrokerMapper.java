package com.github.mattiasgreen.wiremock.async.kafka;

import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Package-private mapping, property-building, and filtering helpers for {@link KafkaMessageBroker}.
 */
final class KafkaBrokerMapper {

    private KafkaBrokerMapper() {}

    static Map<String, Object> buildProducerProps(
            String name, String bootstrapServers, Map<String, String> properties) {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.ACKS_CONFIG, "1");
        props.put(ProducerConfig.RETRIES_CONFIG, 1);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000);
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 4000);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 5000);
        props.put(ProducerConfig.CLIENT_ID_CONFIG, "wiremock-kafka-bridge-" + name);
        props.putAll(properties);
        return props;
    }

    static Map<String, Object> buildDetachedConsumerProps(String bootstrapServers, Map<String, String> properties) {
        Map<String, Object> props = new HashMap<>(properties);
        props.remove(ConsumerConfig.GROUP_ID_CONFIG);
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.CLIENT_ID_CONFIG, "wiremock-detached-peek-" + UUID.randomUUID());
        props.putIfAbsent(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 4000);
        props.putIfAbsent(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000);
        return props;
    }

    static Map<String, Object> buildAdminProps(String name, String bootstrapServers, Map<String, String> properties) {
        Map<String, Object> props = new HashMap<>();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(AdminClientConfig.CLIENT_ID_CONFIG, "wiremock-kafka-admin-" + name);
        props.putIfAbsent(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000);
        props.putIfAbsent(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 4000);
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            String k = entry.getKey();
            if (!"acks".equals(k) && !"compression.type".equals(k)) {
                props.put(k, entry.getValue());
            }
        }
        return props;
    }

    static ProducerRecord<String, String> toProducerRecord(String topic, AsyncMessage message) {
        List<Header> headers = toKafkaHeaders(message.headers());
        long timestamp = message.timestamp() != null ? message.timestamp().toEpochMilli() : System.currentTimeMillis();
        return new ProducerRecord<>(topic, null, timestamp, message.key(), message.payload(), headers);
    }

    private static List<Header> toKafkaHeaders(Map<String, String> rawHeaders) {
        if (rawHeaders == null || rawHeaders.isEmpty()) {
            return Collections.emptyList();
        }
        List<Header> headers = new ArrayList<>(rawHeaders.size());
        for (Map.Entry<String, String> h : rawHeaders.entrySet()) {
            if (h.getKey() == null) {
                continue;
            }
            byte[] valBytes = h.getValue() != null ? h.getValue().getBytes(StandardCharsets.UTF_8) : new byte[0];
            headers.add(new RecordHeader(h.getKey(), valBytes));
        }
        return headers;
    }

    static AsyncMessage toAsyncMessage(String topic, ConsumerRecord<String, String> r) {
        Map<String, String> hdrs = new LinkedHashMap<>();
        String correlationId = "";
        String replyTo = "";
        for (Header h : r.headers()) {
            String val = h.value() != null ? new String(h.value(), StandardCharsets.UTF_8) : "";
            hdrs.put(h.key(), val);
            if (isCorrelationHeader(h.key())) {
                correlationId = val;
            } else if (isReplyToHeader(h.key())) {
                replyTo = val;
            }
        }
        return AsyncMessage.builder()
                .id(topic + "-" + r.partition() + "-" + r.offset())
                .protocol("kafka")
                .destination(topic)
                .key(Objects.requireNonNullElse(r.key(), ""))
                .correlationId(correlationId)
                .replyTo(replyTo)
                .timestamp(Instant.ofEpochMilli(r.timestamp()))
                .headers(hdrs)
                .payload(Objects.requireNonNullElse(r.value(), ""))
                .partition(r.partition())
                .offset(r.offset())
                .build();
    }

    static List<String> filterUserTopics(Set<String> names) {
        List<String> topics = new ArrayList<>();
        for (String t : names) {
            if (!isInternalTopic(t)) {
                topics.add(t);
            }
        }
        Collections.sort(topics);
        return Collections.unmodifiableList(topics);
    }

    static boolean isInternalTopic(String topic) {
        return topic == null
                || topic.isBlank()
                || topic.startsWith("__consumer_offsets")
                || topic.startsWith("__transaction_state")
                || topic.startsWith("_schemas");
    }

    static List<AsyncMessage> sortAndTruncate(List<AsyncMessage> result, int limit) {
        result.sort(Comparator.comparing(AsyncMessage::timestamp).reversed());
        if (limit > 0 && result.size() > limit) {
            return Collections.unmodifiableList(new ArrayList<>(result.subList(0, limit)));
        }
        return Collections.unmodifiableList(result);
    }

    private static boolean isCorrelationHeader(String key) {
        return "x-correlation-id".equalsIgnoreCase(key) || "correlationId".equalsIgnoreCase(key);
    }

    private static boolean isReplyToHeader(String key) {
        return "x-reply-to".equalsIgnoreCase(key) || "replyTo".equalsIgnoreCase(key);
    }
}
