package com.github.mattiasgreen.wiremock.async.kafka;

import com.github.mattiasgreen.wiremock.async.bridge.MessageBroker;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * High-performance Kafka {@link MessageBroker} implementing synchronous upstream acknowledgment,
 * detached non-committing peeking, and virtual-thread connection pooling against remote clusters.
 */
public class KafkaMessageBroker implements MessageBroker, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaMessageBroker.class);
    private static final int DEFAULT_TIMEOUT_SECONDS = 5;

    private final String name;
    private final String bootstrapServers;
    private final Map<String, String> properties;

    private volatile KafkaProducer<String, String> producer;
    private volatile boolean closed = false;

    public KafkaMessageBroker(String name, String bootstrapServers) {
        this(name, bootstrapServers, Collections.emptyMap());
    }

    public KafkaMessageBroker(String name, String bootstrapServers, Map<String, String> properties) {
        this.name = Objects.requireNonNullElse(name, "kafka-broker");
        this.bootstrapServers = Objects.requireNonNull(bootstrapServers, "bootstrapServers must not be null");
        this.properties = properties != null ? Map.copyOf(properties) : Collections.emptyMap();
    }

    public String getName() {
        return name;
    }

    public String getBootstrapServers() {
        return bootstrapServers;
    }

    private synchronized KafkaProducer<String, String> getOrCreateProducer() {
        if (producer == null && !closed) {
            Map<String, Object> props = KafkaBrokerMapper.buildProducerProps(name, bootstrapServers, properties);
            LOG.info("[KAFKA-BROKER] Initializing pooled KafkaProducer to {}", sanitizeForLog(bootstrapServers));
            producer = new KafkaProducer<>(props);
        }
        return producer;
    }

    @Override
    public void send(String topic, AsyncMessage message) {
        if (topic == null || message == null || closed) {
            return;
        }
        KafkaProducer<String, String> p = getOrCreateProducer();
        if (p == null) {
            return;
        }
        ProducerRecord<String, String> record = KafkaBrokerMapper.toProducerRecord(topic, message);
        try {
            // Synchronous Upstream Bridge Acknowledgment (ADR 0023)
            Future<RecordMetadata> future = p.send(record);
            RecordMetadata meta = future.get(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            LOG.debug(
                    "[KAFKA-BROKER] Successfully sent message to {} partition={} offset={}",
                    sanitizeForLog(meta.topic()),
                    meta.partition(),
                    meta.offset());
        } catch (Exception e) {
            String sanitized = sanitizeForLog(e.getMessage());
            LOG.error(
                    "[KAFKA-BROKER] Synchronous bridge dispatch failed to topic {}: {}",
                    sanitizeForLog(topic),
                    sanitized);
            throw new RuntimeException("Synchronous Kafka dispatch failed: " + sanitized, e);
        }
    }

    @Override
    public AsyncMessage poll(String topic) {
        List<AsyncMessage> peeked = peek(topic);
        return !peeked.isEmpty() ? peeked.get(0) : null;
    }

    @Override
    public List<AsyncMessage> peek(String topic) {
        return peek(topic, 0);
    }

    @Override
    public void purge(String channel) {
        purgeTopic(channel);
    }

    /**
     * Performs a detached, non-committing multi-partition browse on the target Kafka topic,
     * reading up to {@code limit} recent records without creating or mutating consumer group offsets.
     */
    @Override
    public List<AsyncMessage> peek(String topic, int limit) {
        if (topic == null || topic.isBlank() || closed) {
            return Collections.emptyList();
        }
        List<AsyncMessage> result = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer =
                new KafkaConsumer<>(KafkaBrokerMapper.buildDetachedConsumerProps(bootstrapServers, properties))) {
            List<TopicPartition> partitions = resolvePartitions(consumer, topic);
            if (!partitions.isEmpty()) {
                pollDetachedPartitions(consumer, topic, partitions, limit, result);
            }
        } catch (RuntimeException e) {
            LOG.debug(
                    "[KAFKA-BROKER] Detached peek failed for topic [{}]: {}",
                    sanitizeForLog(topic),
                    sanitizeForLog(e.getMessage()));
        }
        return KafkaBrokerMapper.sortAndTruncate(result, limit);
    }

    private void pollDetachedPartitions(
            KafkaConsumer<String, String> consumer,
            String topic,
            List<TopicPartition> partitions,
            int limit,
            List<AsyncMessage> result) {
        consumer.assign(partitions);
        Map<TopicPartition, Long> targetEnds = seekToWindow(consumer, partitions, limit);
        if (targetEnds.isEmpty()) {
            return;
        }
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!targetEnds.isEmpty() && System.nanoTime() < deadlineNanos) {
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(250));
            for (ConsumerRecord<String, String> r : records) {
                result.add(KafkaBrokerMapper.toAsyncMessage(topic, r));
            }
            targetEnds.entrySet().removeIf(entry -> consumer.position(entry.getKey()) >= entry.getValue());
        }
    }

    private static Map<TopicPartition, Long> seekToWindow(
            KafkaConsumer<String, String> consumer, List<TopicPartition> partitions, int limit) {
        Map<TopicPartition, Long> begins = consumer.beginningOffsets(partitions, Duration.ofSeconds(3));
        Map<TopicPartition, Long> ends = consumer.endOffsets(partitions, Duration.ofSeconds(3));
        Map<TopicPartition, Long> targetEnds = new LinkedHashMap<>();
        for (TopicPartition tp : partitions) {
            long begin = begins.getOrDefault(tp, 0L);
            long end = ends.getOrDefault(tp, 0L);
            if (end > begin) {
                long startOffset = limit > 0 ? Math.max(begin, end - limit) : begin;
                consumer.seek(tp, startOffset);
                targetEnds.put(tp, end);
            }
        }
        return targetEnds;
    }

    private static List<TopicPartition> resolvePartitions(KafkaConsumer<String, String> consumer, String topic) {
        List<PartitionInfo> infos = consumer.partitionsFor(topic, Duration.ofSeconds(3));
        if (infos == null || infos.isEmpty()) {
            return Collections.emptyList();
        }
        List<TopicPartition> partitions = new ArrayList<>(infos.size());
        for (PartitionInfo info : infos) {
            partitions.add(new TopicPartition(topic, info.partition()));
        }
        return partitions;
    }

    @Override
    public List<AsyncDestination> discoverDestinations() {
        List<String> topics = listChannels();
        List<AsyncDestination> list = new ArrayList<>(topics.size());
        for (String topic : topics) {
            list.add(new AsyncDestination(
                    "kafka:" + name + ":" + topic,
                    "kafka",
                    topic,
                    name,
                    size(topic),
                    Map.of("type", "TOPIC", "discovery", "ADMIN_CLIENT")));
        }
        return Collections.unmodifiableList(list);
    }

    @Override
    public List<String> listChannels() {
        if (closed) {
            return Collections.emptyList();
        }
        try (AdminClient admin =
                AdminClient.create(KafkaBrokerMapper.buildAdminProps(name, bootstrapServers, properties))) {
            Set<String> names = admin.listTopics().names().get(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return KafkaBrokerMapper.filterUserTopics(names);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Collections.emptyList();
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.debug("[KAFKA-BROKER] Failed to list remote Kafka topics: {}", sanitizeForLog(e.getMessage()));
            return Collections.emptyList();
        }
    }

    @Override
    public int size(String topic) {
        if (topic == null || topic.isBlank() || closed) {
            return 0;
        }
        try (KafkaConsumer<String, String> consumer =
                new KafkaConsumer<>(KafkaBrokerMapper.buildDetachedConsumerProps(bootstrapServers, properties))) {
            List<TopicPartition> partitions = resolvePartitions(consumer, topic);
            return partitions.isEmpty() ? 0 : sumPartitionCounts(consumer, partitions);
        } catch (RuntimeException e) {
            LOG.debug(
                    "[KAFKA-BROKER] Failed to calculate size for topic [{}]: {}",
                    sanitizeForLog(topic),
                    sanitizeForLog(e.getMessage()));
            return 0;
        }
    }

    private static int sumPartitionCounts(KafkaConsumer<String, String> consumer, List<TopicPartition> partitions) {
        Map<TopicPartition, Long> begins = consumer.beginningOffsets(partitions, Duration.ofSeconds(3));
        Map<TopicPartition, Long> ends = consumer.endOffsets(partitions, Duration.ofSeconds(3));
        long total = 0;
        for (TopicPartition tp : partitions) {
            long diff = ends.getOrDefault(tp, 0L) - begins.getOrDefault(tp, 0L);
            if (diff > 0) {
                total += diff;
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    /**
     * Advances low-water marks across all partitions of {@code topic} up to their current end offsets.
     */
    public boolean purgeTopic(String topic) {
        if (topic == null || topic.isBlank() || closed) {
            return false;
        }
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                        KafkaBrokerMapper.buildDetachedConsumerProps(bootstrapServers, properties));
                AdminClient admin =
                        AdminClient.create(KafkaBrokerMapper.buildAdminProps(name, bootstrapServers, properties))) {
            List<TopicPartition> partitions = resolvePartitions(consumer, topic);
            if (partitions.isEmpty()) {
                return false;
            }
            deleteBeforeEndOffsets(consumer, admin, partitions);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            LOG.debug(
                    "[KAFKA-BROKER] Failed to purge remote topic [{}]: {}",
                    sanitizeForLog(topic),
                    sanitizeForLog(e.getMessage()));
            return false;
        }
    }

    private static void deleteBeforeEndOffsets(
            KafkaConsumer<String, String> consumer, AdminClient admin, List<TopicPartition> partitions)
            throws ExecutionException, InterruptedException, TimeoutException {
        Map<TopicPartition, Long> ends = consumer.endOffsets(partitions, Duration.ofSeconds(3));
        Map<TopicPartition, RecordsToDelete> toDelete = new LinkedHashMap<>();
        for (Map.Entry<TopicPartition, Long> entry : ends.entrySet()) {
            toDelete.put(entry.getKey(), RecordsToDelete.beforeOffset(entry.getValue()));
        }
        if (!toDelete.isEmpty()) {
            admin.deleteRecords(toDelete).all().get(DEFAULT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
    }

    static boolean isInternalTopic(String topic) {
        return KafkaBrokerMapper.isInternalTopic(topic);
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (producer != null) {
            try {
                producer.close(Duration.ofSeconds(1));
            } catch (Exception e) {
                LOG.debug("[KAFKA-BROKER] Error closing producer: {}", sanitizeForLog(e.getMessage()));
            }
            producer = null;
        }
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }
}
