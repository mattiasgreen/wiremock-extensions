package com.github.mattiasgreen.wiremock.async.kafka;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.apache.kafka.clients.consumer.ConsumerPartitionAssignor;
import org.apache.kafka.clients.consumer.internals.ConsumerProtocol;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.message.ApiVersionsResponseData;
import org.apache.kafka.common.message.FetchRequestData;
import org.apache.kafka.common.message.FetchResponseData;
import org.apache.kafka.common.message.FindCoordinatorRequestData;
import org.apache.kafka.common.message.FindCoordinatorResponseData;
import org.apache.kafka.common.message.HeartbeatResponseData;
import org.apache.kafka.common.message.InitProducerIdResponseData;
import org.apache.kafka.common.message.JoinGroupRequestData;
import org.apache.kafka.common.message.JoinGroupResponseData;
import org.apache.kafka.common.message.ListOffsetsRequestData;
import org.apache.kafka.common.message.ListOffsetsResponseData;
import org.apache.kafka.common.message.MetadataRequestData;
import org.apache.kafka.common.message.MetadataResponseData;
import org.apache.kafka.common.message.OffsetCommitRequestData;
import org.apache.kafka.common.message.OffsetCommitResponseData;
import org.apache.kafka.common.message.OffsetFetchRequestData;
import org.apache.kafka.common.message.OffsetFetchResponseData;
import org.apache.kafka.common.message.ProduceRequestData;
import org.apache.kafka.common.message.ProduceResponseData;
import org.apache.kafka.common.message.SyncGroupRequestData;
import org.apache.kafka.common.message.SyncGroupResponseData;
import org.apache.kafka.common.protocol.ApiKeys;
import org.apache.kafka.common.protocol.ApiMessage;
import org.apache.kafka.common.protocol.ByteBufferAccessor;
import org.apache.kafka.common.record.MemoryRecords;
import org.apache.kafka.common.record.Record;
import org.apache.kafka.common.record.Records;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Package-private Kafka wire protocol request handlers backing {@link KafkaWireCodec}.
 */
final class KafkaWireHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(KafkaWireHandlers.class);
    private static final List<ApiKeys> SUPPORTED_KEYS = List.of(
            ApiKeys.PRODUCE,
            ApiKeys.FETCH,
            ApiKeys.LIST_OFFSETS,
            ApiKeys.METADATA,
            ApiKeys.OFFSET_COMMIT,
            ApiKeys.OFFSET_FETCH,
            ApiKeys.FIND_COORDINATOR,
            ApiKeys.JOIN_GROUP,
            ApiKeys.HEARTBEAT,
            ApiKeys.SYNC_GROUP,
            ApiKeys.API_VERSIONS,
            ApiKeys.INIT_PRODUCER_ID);

    private final int port;
    private final KafkaTopicLogCoordinator coordinator;
    private final Consumer<KafkaProduceRecord> recordConsumer;

    KafkaWireHandlers(int port, KafkaTopicLogCoordinator coordinator, Consumer<KafkaProduceRecord> recordConsumer) {
        this.port = port;
        this.coordinator = coordinator;
        this.recordConsumer = recordConsumer;
    }

    Map<ApiKeys, KafkaWireCodec.FrameHandler> buildDispatchTable() {
        Map<ApiKeys, KafkaWireCodec.FrameHandler> table = new EnumMap<>(ApiKeys.class);
        table.put(ApiKeys.API_VERSIONS, (a, v) -> handleApiVersions());
        table.put(ApiKeys.METADATA, this::handleMetadata);
        table.put(ApiKeys.INIT_PRODUCER_ID, (a, v) -> handleInitProducerId());
        table.put(ApiKeys.PRODUCE, this::handleProduce);
        table.put(ApiKeys.FIND_COORDINATOR, this::handleFindCoordinator);
        table.put(ApiKeys.JOIN_GROUP, this::handleJoinGroup);
        table.put(ApiKeys.SYNC_GROUP, this::handleSyncGroup);
        table.put(ApiKeys.HEARTBEAT, (a, v) -> handleHeartbeat());
        table.put(ApiKeys.LIST_OFFSETS, this::handleListOffsets);
        table.put(ApiKeys.FETCH, this::handleFetch);
        table.put(ApiKeys.OFFSET_COMMIT, this::handleOffsetCommit);
        table.put(ApiKeys.OFFSET_FETCH, this::handleOffsetFetch);
        return table;
    }

    private ApiMessage handleApiVersions() {
        ApiVersionsResponseData data = new ApiVersionsResponseData().setErrorCode((short) 0);
        for (ApiKeys key : SUPPORTED_KEYS) {
            short maxVer = (key == ApiKeys.OFFSET_FETCH) ? (short) 7 : key.latestVersion();
            data.apiKeys()
                    .add(new ApiVersionsResponseData.ApiVersion()
                            .setApiKey(key.id)
                            .setMinVersion(key.oldestVersion())
                            .setMaxVersion(maxVer));
        }
        return data;
    }

    private ApiMessage handleMetadata(ByteBufferAccessor accessor, short version) {
        MetadataRequestData req = new MetadataRequestData(accessor, version);
        MetadataResponseData data = new MetadataResponseData()
                .setThrottleTimeMs(0)
                .setClusterId("wiremock-mock-cluster")
                .setControllerId(0);
        data.brokers()
                .add(new MetadataResponseData.MetadataResponseBroker()
                        .setNodeId(0)
                        .setHost("127.0.0.1")
                        .setPort(port)
                        .setRack(null));
        for (String topic : resolveMetadataTopics(req)) {
            data.topics().add(buildTopicMetadata(topic));
        }
        return data;
    }

    private List<String> resolveMetadataTopics(MetadataRequestData req) {
        List<String> requestedTopics = new ArrayList<>();
        if (req.topics() != null) {
            for (MetadataRequestData.MetadataRequestTopic t : req.topics()) {
                if (t.name() != null && !t.name().isBlank()) {
                    requestedTopics.add(t.name());
                }
            }
        }
        if (requestedTopics.isEmpty()) {
            Set<String> knownTopics = coordinator.listTopics();
            requestedTopics.addAll(knownTopics.isEmpty() ? List.of("orders.events") : knownTopics);
        }
        return requestedTopics;
    }

    private static MetadataResponseData.MetadataResponseTopic buildTopicMetadata(String topic) {
        MetadataResponseData.MetadataResponseTopic tData = new MetadataResponseData.MetadataResponseTopic()
                .setErrorCode((short) 0)
                .setName(topic)
                .setIsInternal(false);
        tData.partitions()
                .add(new MetadataResponseData.MetadataResponsePartition()
                        .setErrorCode((short) 0)
                        .setPartitionIndex(0)
                        .setLeaderId(0)
                        .setLeaderEpoch(0)
                        .setReplicaNodes(List.of(0))
                        .setIsrNodes(List.of(0))
                        .setOfflineReplicas(Collections.emptyList()));
        return tData;
    }

    private static ApiMessage handleInitProducerId() {
        return new InitProducerIdResponseData()
                .setErrorCode((short) 0)
                .setProducerId(1000L)
                .setProducerEpoch((short) 0)
                .setThrottleTimeMs(0);
    }

    private ApiMessage handleFindCoordinator(ByteBufferAccessor accessor, short version) {
        FindCoordinatorRequestData req = new FindCoordinatorRequestData(accessor, version);
        FindCoordinatorResponseData data =
                new FindCoordinatorResponseData().setErrorCode((short) 0).setThrottleTimeMs(0);
        if (version >= 4) {
            data.coordinators()
                    .add(new FindCoordinatorResponseData.Coordinator()
                            .setKey(resolveCoordinatorKey(req))
                            .setNodeId(0)
                            .setHost("127.0.0.1")
                            .setPort(port)
                            .setErrorCode((short) 0));
        } else {
            data.setNodeId(0).setHost("127.0.0.1").setPort(port);
        }
        return data;
    }

    private static String resolveCoordinatorKey(FindCoordinatorRequestData req) {
        if (req.key() != null) {
            return req.key();
        }
        return !req.coordinatorKeys().isEmpty() ? req.coordinatorKeys().get(0) : "default";
    }

    private ApiMessage handleJoinGroup(ByteBufferAccessor accessor, short version) {
        JoinGroupRequestData req = new JoinGroupRequestData(accessor, version);
        String memberId = req.memberId().isEmpty() ? "wm-consumer-" + UUID.randomUUID() : req.memberId();
        byte[] clientMetadata = captureMemberSubscription(req, memberId);

        JoinGroupResponseData data = new JoinGroupResponseData()
                .setErrorCode((short) 0)
                .setGenerationId(1)
                .setProtocolType("consumer")
                .setProtocolName("range")
                .setLeader(memberId)
                .setMemberId(memberId)
                .setThrottleTimeMs(0);
        data.members()
                .add(new JoinGroupResponseData.JoinGroupResponseMember()
                        .setMemberId(memberId)
                        .setMetadata(clientMetadata));
        return data;
    }

    private byte[] captureMemberSubscription(JoinGroupRequestData req, String memberId) {
        if (req.protocols().isEmpty()) {
            return new byte[0];
        }
        byte[] metadata = req.protocols().iterator().next().metadata();
        try {
            var sub = ConsumerProtocol.deserializeSubscription(ByteBuffer.wrap(metadata));
            if (sub.topics() != null && !sub.topics().isEmpty()) {
                coordinator.recordMemberSubscription(memberId, sub.topics());
            }
        } catch (RuntimeException e) {
            LOG.debug(
                    "[KAFKA-SINK] Unable to parse subscription metadata: {}",
                    KafkaWireCodec.sanitizeLog(e.getMessage()));
        }
        return metadata;
    }

    private ApiMessage handleSyncGroup(ByteBufferAccessor accessor, short version) {
        SyncGroupRequestData req = new SyncGroupRequestData(accessor, version);
        byte[] rawAssignment = findRequestedAssignment(req);
        if (rawAssignment.length == 0) {
            rawAssignment = buildDefaultAssignment(req.memberId());
        }
        return new SyncGroupResponseData()
                .setErrorCode((short) 0)
                .setProtocolType("consumer")
                .setProtocolName("range")
                .setAssignment(rawAssignment)
                .setThrottleTimeMs(0);
    }

    private static byte[] findRequestedAssignment(SyncGroupRequestData req) {
        if (req.assignments() == null) {
            return new byte[0];
        }
        for (SyncGroupRequestData.SyncGroupRequestAssignment a : req.assignments()) {
            if (req.memberId().equals(a.memberId()) && a.assignment() != null && a.assignment().length > 0) {
                return a.assignment();
            }
        }
        return new byte[0];
    }

    private byte[] buildDefaultAssignment(String memberId) {
        List<String> subscribedTopics = coordinator.getMemberSubscription(memberId);
        List<TopicPartition> partitions = new ArrayList<>();
        List<String> effectiveTopics = subscribedTopics.isEmpty() ? List.of("orders.events") : subscribedTopics;
        for (String topic : effectiveTopics) {
            partitions.add(new TopicPartition(topic, 0));
        }
        ByteBuffer buffer = ConsumerProtocol.serializeAssignment(new ConsumerPartitionAssignor.Assignment(partitions));
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    private static ApiMessage handleHeartbeat() {
        return new HeartbeatResponseData().setErrorCode((short) 0).setThrottleTimeMs(0);
    }

    private ApiMessage handleListOffsets(ByteBufferAccessor accessor, short version) {
        ListOffsetsRequestData req = new ListOffsetsRequestData(accessor, version);
        ListOffsetsResponseData data = new ListOffsetsResponseData().setThrottleTimeMs(0);
        for (ListOffsetsRequestData.ListOffsetsTopic t : req.topics()) {
            data.topics().add(buildListOffsetsTopicResponse(t));
        }
        return data;
    }

    private ListOffsetsResponseData.ListOffsetsTopicResponse buildListOffsetsTopicResponse(
            ListOffsetsRequestData.ListOffsetsTopic topic) {
        ListOffsetsResponseData.ListOffsetsTopicResponse tResp =
                new ListOffsetsResponseData.ListOffsetsTopicResponse().setName(topic.name());
        for (ListOffsetsRequestData.ListOffsetsPartition p : topic.partitions()) {
            long offset = coordinator.listOffset(topic.name(), p.partitionIndex(), p.timestamp());
            tResp.partitions()
                    .add(new ListOffsetsResponseData.ListOffsetsPartitionResponse()
                            .setPartitionIndex(p.partitionIndex())
                            .setErrorCode((short) 0)
                            .setTimestamp(-1L)
                            .setOffset(offset)
                            .setLeaderEpoch(0));
        }
        return tResp;
    }

    private ApiMessage handleOffsetCommit(ByteBufferAccessor accessor, short version) {
        OffsetCommitRequestData req = new OffsetCommitRequestData(accessor, version);
        OffsetCommitResponseData data = new OffsetCommitResponseData().setThrottleTimeMs(0);
        for (OffsetCommitRequestData.OffsetCommitRequestTopic t : req.topics()) {
            OffsetCommitResponseData.OffsetCommitResponseTopic tResp =
                    new OffsetCommitResponseData.OffsetCommitResponseTopic().setName(t.name());
            for (OffsetCommitRequestData.OffsetCommitRequestPartition p : t.partitions()) {
                coordinator.commitOffset(req.groupId(), t.name(), p.partitionIndex(), p.committedOffset());
                tResp.partitions()
                        .add(new OffsetCommitResponseData.OffsetCommitResponsePartition()
                                .setPartitionIndex(p.partitionIndex())
                                .setErrorCode((short) 0));
            }
            data.topics().add(tResp);
        }
        return data;
    }

    private ApiMessage handleOffsetFetch(ByteBufferAccessor accessor, short version) {
        OffsetFetchRequestData req = new OffsetFetchRequestData(accessor, version);
        OffsetFetchResponseData data =
                new OffsetFetchResponseData().setErrorCode((short) 0).setThrottleTimeMs(0);
        if (req.topics() != null) {
            populateRequestedOffsets(req, data);
        } else {
            populateAllCommittedOffsets(req.groupId(), data);
        }
        return data;
    }

    private void populateRequestedOffsets(OffsetFetchRequestData req, OffsetFetchResponseData data) {
        for (OffsetFetchRequestData.OffsetFetchRequestTopic t : req.topics()) {
            OffsetFetchResponseData.OffsetFetchResponseTopic tResp =
                    new OffsetFetchResponseData.OffsetFetchResponseTopic().setName(t.name());
            for (int partition : t.partitionIndexes()) {
                long committed = coordinator.fetchCommittedOffset(req.groupId(), t.name(), partition);
                tResp.partitions().add(buildOffsetFetchPartition(partition, committed));
            }
            data.topics().add(tResp);
        }
    }

    private void populateAllCommittedOffsets(String groupId, OffsetFetchResponseData data) {
        Map<String, OffsetFetchResponseData.OffsetFetchResponseTopic> byTopic = new LinkedHashMap<>();
        for (Map.Entry<KafkaTopicLogCoordinator.TopicPartitionKey, Long> entry :
                coordinator.fetchAllCommittedOffsets(groupId).entrySet()) {
            KafkaTopicLogCoordinator.TopicPartitionKey tp = entry.getKey();
            OffsetFetchResponseData.OffsetFetchResponseTopic tResp = byTopic.computeIfAbsent(
                    tp.topic(), name -> new OffsetFetchResponseData.OffsetFetchResponseTopic().setName(name));
            tResp.partitions().add(buildOffsetFetchPartition(tp.partition(), entry.getValue()));
        }
        data.topics().addAll(byTopic.values());
    }

    private static OffsetFetchResponseData.OffsetFetchResponsePartition buildOffsetFetchPartition(
            int partition, long committed) {
        return new OffsetFetchResponseData.OffsetFetchResponsePartition()
                .setPartitionIndex(partition)
                .setCommittedOffset(committed)
                .setCommittedLeaderEpoch(0)
                .setMetadata(null)
                .setErrorCode((short) 0);
    }

    private ApiMessage handleFetch(ByteBufferAccessor accessor, short version) {
        FetchRequestData req = new FetchRequestData(accessor, version);
        FetchResponseData data =
                new FetchResponseData().setErrorCode((short) 0).setSessionId(0).setThrottleTimeMs(0);
        for (FetchRequestData.FetchTopic topic : req.topics()) {
            data.responses().add(buildFetchTopicResponse(topic));
        }
        return data;
    }

    private FetchResponseData.FetchableTopicResponse buildFetchTopicResponse(FetchRequestData.FetchTopic topic) {
        FetchResponseData.FetchableTopicResponse tResp =
                new FetchResponseData.FetchableTopicResponse().setTopic(topic.topic());
        for (FetchRequestData.FetchPartition partition : topic.partitions()) {
            KafkaTopicLogCoordinator.FetchSlice slice =
                    coordinator.fetch(topic.topic(), partition.partition(), partition.fetchOffset());
            FetchResponseData.PartitionData pData = new FetchResponseData.PartitionData()
                    .setPartitionIndex(partition.partition())
                    .setErrorCode((short) 0)
                    .setHighWatermark(slice.highWatermark())
                    .setLastStableOffset(slice.highWatermark())
                    .setLogStartOffset(slice.logStartOffset())
                    .setRecords(
                            slice.records().isEmpty()
                                    ? MemoryRecords.EMPTY
                                    : KafkaWireCodec.buildMemoryRecords(slice.records()));
            tResp.partitions().add(pData);
        }
        return tResp;
    }

    private ApiMessage handleProduce(ByteBufferAccessor accessor, short version) {
        ProduceRequestData req = new ProduceRequestData(accessor, version);
        ProduceResponseData data = new ProduceResponseData().setThrottleTimeMs(0);
        for (ProduceRequestData.TopicProduceData t : req.topicData()) {
            data.responses().add(buildProduceTopicResponse(t));
        }
        return data;
    }

    private ProduceResponseData.TopicProduceResponse buildProduceTopicResponse(ProduceRequestData.TopicProduceData t) {
        ProduceResponseData.TopicProduceResponse tResp =
                new ProduceResponseData.TopicProduceResponse().setName(t.name());
        for (ProduceRequestData.PartitionProduceData p : t.partitionData()) {
            long baseOffset = appendPartitionRecords(t.name(), p);
            tResp.partitionResponses()
                    .add(new ProduceResponseData.PartitionProduceResponse()
                            .setIndex(p.index())
                            .setErrorCode((short) 0)
                            .setBaseOffset(baseOffset)
                            .setLogAppendTimeMs(System.currentTimeMillis())
                            .setLogStartOffset(coordinator.logStartOffset(t.name(), p.index())));
        }
        return tResp;
    }

    private long appendPartitionRecords(String topic, ProduceRequestData.PartitionProduceData partition) {
        long baseOffset = -1L;
        if (partition.records() instanceof Records records) {
            for (Record r : records.records()) {
                KafkaProduceRecord appended = appendSingleRecord(topic, partition.index(), r);
                if (baseOffset < 0L) {
                    baseOffset = appended.offset();
                }
                recordConsumer.accept(appended);
            }
        }
        return baseOffset < 0L ? coordinator.highWatermark(topic, partition.index()) : baseOffset;
    }

    private KafkaProduceRecord appendSingleRecord(String topic, int partitionIndex, Record r) {
        String key = r.hasKey() ? StandardCharsets.UTF_8.decode(r.key()).toString() : "";
        String value = r.hasValue() ? StandardCharsets.UTF_8.decode(r.value()).toString() : "";
        Map<String, String> headers = decodeRecordHeaders(r.headers());
        return coordinator.append(topic, partitionIndex, key, value, headers, r.timestamp());
    }

    private static Map<String, String> decodeRecordHeaders(Header[] rawHeaders) {
        Map<String, String> headers = new HashMap<>();
        if (rawHeaders != null) {
            for (Header h : rawHeaders) {
                headers.put(h.key(), h.value() != null ? new String(h.value(), StandardCharsets.UTF_8) : "");
            }
        }
        return headers;
    }
}
