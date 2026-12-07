package com.github.mattiasgreen.wiremock.async.engine;

import com.github.mattiasgreen.wiremock.async.amqp.AmqpServer;
import com.github.mattiasgreen.wiremock.async.bridge.InMemoryMessageBroker;
import com.github.mattiasgreen.wiremock.async.bridge.MessageBroker;
import com.github.mattiasgreen.wiremock.async.connection.AsyncBrokerRegistry;
import com.github.mattiasgreen.wiremock.async.connection.BrokerConnection;
import com.github.mattiasgreen.wiremock.async.core.InboundRoutingRules;
import com.github.mattiasgreen.wiremock.async.core.MediationOutcome;
import com.github.mattiasgreen.wiremock.async.core.SyntheticMediationEnvelope;
import com.github.mattiasgreen.wiremock.async.core.SyntheticRequestSpec;
import com.github.mattiasgreen.wiremock.async.core.UpstreamForwardPlan;
import com.github.mattiasgreen.wiremock.async.destination.AmqpServerDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.destination.BrokerRegistryDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.destination.DestinationProvider;
import com.github.mattiasgreen.wiremock.async.destination.InMemoryDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.destination.KafkaWireSinkDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaProduceRecord;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaWireSink;
import com.github.mattiasgreen.wiremock.async.model.AsyncFeedRecord;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.mattiasgreen.wiremock.async.model.AsyncMetadata;
import com.github.mattiasgreen.wiremock.async.model.AsyncMode;
import com.github.mattiasgreen.wiremock.async.model.AsyncProduceDirective;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.matching.ContentPattern;
import com.github.tomakehurst.wiremock.matching.MultiValuePattern;
import com.github.tomakehurst.wiremock.matching.RequestPattern;
import com.github.tomakehurst.wiremock.matching.StringValuePattern;
import com.github.tomakehurst.wiremock.store.InMemoryStubMappingStore;
import com.github.tomakehurst.wiremock.store.StubMappingStore;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deep asynchronous messaging engine unifying in-process Kafka wire sinks,
 * AMQP 1.0 servers, queue bridging, priority wildcard routing, offline stub harvesting,
 * authentic WireMock {@link ServeEvent} journaling, and 4-pillar 502 failure troubleshooting.
 */
public class AsyncEngine implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncEngine.class);
    private static final List<String> BUILT_IN_PROTOCOLS = List.of("in-memory", "kafka", "amqp", "ibmmq");

    private final AtomicLong messagesConsumed = new AtomicLong(0);
    private final AtomicLong messagesProduced = new AtomicLong(0);
    private final AtomicLong messagesProxied = new AtomicLong(0);
    private final AtomicLong proxyErrors = new AtomicLong(0);

    private final Map<String, BiConsumer<String, AsyncMessage>> destinationPublishers = new ConcurrentHashMap<>();
    private final List<DestinationProvider> builtInAdapters;
    private final Map<String, DestinationProvider> registryAdapters = new ConcurrentHashMap<>();
    private final List<DestinationProvider> destinationProviders = new CopyOnWriteArrayList<>();
    private final List<Thread> activeSubscriptions = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Object sinkLifecycleLock = new Object();

    private volatile StubMappingStore stubStore = new InMemoryStubMappingStore();
    private volatile boolean usingInternalStubStore = true;
    private volatile Supplier<Collection<DestinationProvider>> extensionProvidersSupplier;
    private volatile Consumer<ServeEvent> journalConsumer;
    private volatile MessageBroker testBroker;
    private volatile MessageBroker upstreamBroker;
    private volatile boolean usingDefaultUpstreamBroker = true;
    private volatile AsyncBrokerRegistry brokerRegistry;
    private volatile KafkaWireSink kafkaSink;
    private volatile AmqpServer amqpServer;

    private AsyncEngine(AsyncBrokerRegistry brokerRegistry) {
        this.testBroker = new InMemoryMessageBroker("default-test-broker");
        this.upstreamBroker = new InMemoryMessageBroker("default-upstream-broker");
        this.brokerRegistry = Objects.requireNonNull(brokerRegistry, "brokerRegistry must not be null");
        this.builtInAdapters = List.of(
                new InMemoryDestinationAdapter(() -> this.testBroker),
                new KafkaWireSinkDestinationAdapter(() -> this.kafkaSink),
                new AmqpServerDestinationAdapter(() -> this.amqpServer));
    }

    public static AsyncEngine create() {
        return new AsyncEngine(AsyncBrokerRegistry.create());
    }

    public static AsyncEngine create(MessageBroker testBroker, MessageBroker upstreamBroker) {
        return create(testBroker, upstreamBroker, AsyncBrokerRegistry.create());
    }

    public static AsyncEngine create(
            MessageBroker testBroker, MessageBroker upstreamBroker, AsyncBrokerRegistry brokerRegistry) {
        AsyncEngine engine = new AsyncEngine(brokerRegistry);
        engine.setBrokers(testBroker, upstreamBroker);
        return engine;
    }

    public void setBrokerRegistry(AsyncBrokerRegistry brokerRegistry) {
        this.brokerRegistry = Objects.requireNonNull(brokerRegistry, "brokerRegistry must not be null");
    }

    public AsyncBrokerRegistry getBrokerRegistry() {
        return brokerRegistry;
    }

    public void setStubStore(StubMappingStore stubStore) {
        this.stubStore = Objects.requireNonNull(stubStore, "stubStore must not be null");
        this.usingInternalStubStore = false;
    }

    public StubMappingStore getStubStore() {
        return stubStore;
    }

    public void setExtensionProvidersSupplier(Supplier<Collection<DestinationProvider>> supplier) {
        this.extensionProvidersSupplier = supplier;
    }

    public void setJournalConsumer(Consumer<ServeEvent> consumer) {
        this.journalConsumer = consumer;
    }

    public Consumer<ServeEvent> getJournalConsumer() {
        return journalConsumer;
    }

    private void recordServeEvent(ServeEvent event) {
        if (event == null || journalConsumer == null) {
            return;
        }
        try {
            journalConsumer.accept(event);
        } catch (Exception e) {
            LOG.error(
                    "[ASYNC-ENGINE] Failed to record ServeEvent in journal consumer: {}",
                    sanitizeForLog(e.getMessage()),
                    e);
        }
    }

    public void startKafkaSink(int port, Consumer<KafkaProduceRecord> recordConsumer) throws InterruptedException {
        synchronized (sinkLifecycleLock) {
            if (kafkaSink != null && kafkaSink.isRunning()) {
                kafkaSink.close();
            }
            KafkaWireSink sink = new KafkaWireSink(port, record -> handleKafkaInboundRecord(record, recordConsumer));
            sink.start();
            kafkaSink = sink;
        }
    }

    private void handleKafkaInboundRecord(KafkaProduceRecord record, Consumer<KafkaProduceRecord> recordConsumer) {
        InboundRoutingRules.CorrelationContext ctx = InboundRoutingRules.extractCorrelationContext(record.headers());
        AsyncMessage inbound = AsyncMessage.builder()
                .id(record.recordId())
                .protocol("kafka")
                .destination(record.topic())
                .key(record.key())
                .correlationId(ctx.correlationId())
                .replyTo(ctx.replyTo())
                .payload(record.value())
                .headers(record.headers())
                .partition(record.partition())
                .offset(record.offset())
                .build();
        if (recordConsumer != null) {
            recordConsumer.accept(record);
        }
        Thread.ofVirtual()
                .name("async-kafka-inbound-", 0)
                .start(() -> mediateInboundMessage(inbound, false, "ACKNOWLEDGED"));
    }

    public void stopKafkaSink() {
        synchronized (sinkLifecycleLock) {
            if (kafkaSink != null) {
                kafkaSink.close();
                kafkaSink = null;
            }
        }
    }

    public boolean isKafkaSinkRunning() {
        KafkaWireSink sink = kafkaSink;
        return sink != null && sink.isRunning();
    }

    public int getKafkaSinkPort() {
        KafkaWireSink sink = kafkaSink;
        return sink != null ? sink.getPort() : -1;
    }

    public void stageKafkaFeed(KafkaProduceRecord record) {
        KafkaWireSink sink = kafkaSink;
        if (sink != null && record != null) {
            sink.stageRecord(record);
        }
    }

    public void startAmqpServer(int port) throws InterruptedException {
        startAmqpServer(port, null);
    }

    public void startAmqpServer(int port, Consumer<AsyncMessage> messageConsumer) throws InterruptedException {
        synchronized (sinkLifecycleLock) {
            if (amqpServer != null && amqpServer.isRunning()) {
                amqpServer.close();
            }
            AmqpServer server = new AmqpServer(port, msg -> handleAmqpInboundMessage(msg, messageConsumer));
            server.start();
            amqpServer = server;
        }
    }

    private void handleAmqpInboundMessage(AsyncMessage msg, Consumer<AsyncMessage> messageConsumer) {
        Thread.ofVirtual().name("async-amqp-inbound-", 0).start(() -> {
            boolean mediated = mediateInboundMessage(msg, false, "SETTLED");
            if (!mediated) {
                testBroker.send(msg.destination(), msg);
            }
            if (messageConsumer != null) {
                messageConsumer.accept(msg);
            }
        });
    }

    public void stopAmqpServer() {
        synchronized (sinkLifecycleLock) {
            if (amqpServer != null) {
                amqpServer.close();
                amqpServer = null;
            }
        }
    }

    public boolean isAmqpServerRunning() {
        AmqpServer server = amqpServer;
        return server != null && server.isRunning();
    }

    public int getAmqpServerPort() {
        AmqpServer server = amqpServer;
        return server != null ? server.getPort() : -1;
    }

    public void stageAmqpFeed(String queue, AsyncMessage message) {
        AmqpServer server = amqpServer;
        if (server != null && queue != null && message != null) {
            server.stageFeedMessage(queue, message);
        }
    }

    public void registerDestinationProvider(DestinationProvider provider) {
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(provider.getProtocol(), "provider protocol must not be null");
        if (!destinationProviders.contains(provider)) {
            destinationProviders.add(provider);
        }
        String proto = sanitizeForLog(provider.getProtocol().toLowerCase(Locale.ROOT));
        LOG.info("[ASYNC-ENGINE] Registered destination provider for protocol [{}]", proto);
    }

    private List<DestinationProvider> discoveredExtensionProviders() {
        Supplier<Collection<DestinationProvider>> supplier = extensionProvidersSupplier;
        if (supplier == null) {
            return Collections.emptyList();
        }
        Collection<DestinationProvider> discovered = supplier.get();
        if (discovered == null || discovered.isEmpty()) {
            return Collections.emptyList();
        }
        List<DestinationProvider> valid = new ArrayList<>(discovered.size());
        for (DestinationProvider provider : discovered) {
            if (provider != null && provider.getProtocol() != null) {
                valid.add(provider);
            }
        }
        return valid;
    }

    private List<DestinationProvider> resolveAdapters(String protocol) {
        String proto = protocol.toLowerCase(Locale.ROOT);
        List<DestinationProvider> adapters = new ArrayList<>();
        addMatchingAdapters(adapters, builtInAdapters, proto);
        adapters.add(registryAdapters.computeIfAbsent(
                proto, p -> new BrokerRegistryDestinationAdapter(p, () -> this.brokerRegistry)));
        addMatchingAdapters(adapters, discoveredExtensionProviders(), proto);
        addMatchingAdapters(adapters, destinationProviders, proto);
        return adapters;
    }

    private static void addMatchingAdapters(
            List<DestinationProvider> target, Collection<DestinationProvider> source, String proto) {
        for (DestinationProvider candidate : source) {
            if (proto.equals(candidate.getProtocol().toLowerCase(Locale.ROOT)) && !target.contains(candidate)) {
                target.add(candidate);
            }
        }
    }

    private Set<String> allKnownProtocols() {
        Set<String> protocols = new LinkedHashSet<>(BUILT_IN_PROTOCOLS);
        addRegistryProtocols(protocols);
        addProviderProtocols(protocols, discoveredExtensionProviders());
        addProviderProtocols(protocols, destinationProviders);
        return protocols;
    }

    private void addRegistryProtocols(Set<String> protocols) {
        AsyncBrokerRegistry registry = brokerRegistry;
        if (registry == null) {
            return;
        }
        for (BrokerConnection conn : registry.listConnections()) {
            if (conn.protocol() != null && !conn.protocol().isBlank()) {
                protocols.add(conn.protocol().toLowerCase(Locale.ROOT));
            }
        }
    }

    private static void addProviderProtocols(Set<String> protocols, Collection<DestinationProvider> providers) {
        for (DestinationProvider provider : providers) {
            protocols.add(provider.getProtocol().toLowerCase(Locale.ROOT));
        }
    }

    public Optional<DestinationProvider> getDestinationProvider(String protocol) {
        if (protocol == null) {
            return Optional.empty();
        }
        String target = protocol.toLowerCase(Locale.ROOT);
        for (int i = destinationProviders.size() - 1; i >= 0; i--) {
            DestinationProvider provider = destinationProviders.get(i);
            if (target.equals(provider.getProtocol().toLowerCase(Locale.ROOT))) {
                return Optional.of(provider);
            }
        }
        return discoveredExtensionProviders().stream()
                .filter(p -> target.equals(p.getProtocol().toLowerCase(Locale.ROOT)))
                .findFirst();
    }

    public List<AsyncDestination> listAllDestinations() {
        List<AsyncDestination> result = new ArrayList<>();
        for (String proto : allKnownProtocols()) {
            collectDestinationsForProtocol(result, proto);
        }
        return Collections.unmodifiableList(result);
    }

    private void collectDestinationsForProtocol(List<AsyncDestination> result, String protocol) {
        for (DestinationProvider adapter : resolveAdapters(protocol)) {
            List<AsyncDestination> discovered = adapter.listDestinations();
            if (discovered != null && !discovered.isEmpty()) {
                result.addAll(discovered);
            }
        }
    }

    public List<AsyncMessage> peekMessages(String protocol, String destination, int limit) {
        if (protocol == null || destination == null || destination.isBlank()) {
            return Collections.emptyList();
        }
        String proto = protocol.toLowerCase(Locale.ROOT);
        List<AsyncMessage> result = new ArrayList<>();
        for (DestinationProvider adapter : resolveAdapters(proto)) {
            if (limit > 0 && result.size() >= limit) {
                break;
            }
            int remaining = limit > 0 ? limit - result.size() : 0;
            appendBounded(result, adapter.peekMessages(destination, remaining), remaining, limit > 0);
        }
        return Collections.unmodifiableList(result);
    }

    private static void appendBounded(
            List<AsyncMessage> target, List<AsyncMessage> source, int remaining, boolean bounded) {
        if (source == null || source.isEmpty()) {
            return;
        }
        if (bounded && source.size() > remaining) {
            target.addAll(source.subList(0, remaining));
        } else {
            target.addAll(source);
        }
    }

    public boolean deleteMessage(String protocol, String destination, String messageId) {
        if (isBlank(protocol) || isBlank(destination) || isBlank(messageId)) {
            return false;
        }
        String proto = protocol.toLowerCase(Locale.ROOT);
        for (DestinationProvider adapter : resolveAdapters(proto)) {
            if (adapter.deleteMessage(destination, messageId)) {
                return true;
            }
        }
        return false;
    }

    public void purgeDestination(String protocol, String destination) {
        if (isBlank(protocol) || isBlank(destination)) {
            return;
        }
        String proto = protocol.toLowerCase(Locale.ROOT);
        for (DestinationProvider adapter : resolveAdapters(proto)) {
            adapter.purgeDestination(destination);
        }
    }

    public boolean publishMessage(String protocol, String destination, AsyncMessage msg) {
        if (protocol == null || isBlank(destination) || msg == null) {
            return false;
        }
        String proto = InboundRoutingRules.normalizePublishProtocol(protocol);
        AsyncMessage canonical = normalizeMessage(proto, destination, msg);
        boolean published = dispatchToAdaptersAndPublishers(proto, destination, canonical);
        if (published) {
            recordPublishedEvent(destination, canonical);
        }
        return published;
    }

    private boolean dispatchToAdaptersAndPublishers(String proto, String destination, AsyncMessage canonical) {
        boolean published = false;
        for (DestinationProvider adapter : resolveAdapters(proto)) {
            if (adapter.publishMessage(destination, canonical)) {
                published = true;
            }
        }
        BiConsumer<String, AsyncMessage> pub = destinationPublishers.get(destination);
        if (pub != null) {
            pub.accept(destination, canonical);
            published = true;
        }
        return published;
    }

    public void registerPublisher(String destination, BiConsumer<String, AsyncMessage> publisher) {
        if (destination != null && publisher != null) {
            destinationPublishers.put(destination, publisher);
        }
    }

    public void publish(String destination, AsyncMessage message) {
        if (isBlank(destination) || message == null) {
            return;
        }
        String proto = InboundRoutingRules.normalizePublishProtocol(Objects.requireNonNullElse(message.protocol(), ""));
        if (!publishMessage(proto, destination, message)) {
            String fallbackProto = !isBlank(message.protocol()) ? message.protocol() : "in-memory";
            AsyncMessage fallback = normalizeMessage(fallbackProto, destination, message);
            testBroker.send(destination, fallback);
            recordPublishedEvent(destination, fallback);
        }
    }

    private void recordPublishedEvent(String destination, AsyncMessage message) {
        messagesProduced.incrementAndGet();
        ServeEvent se = AsyncServeEventMediation.fromAsyncMessage(
                message, 200, InboundRoutingRules.formatPublishedBody(destination), null, null);
        recordServeEvent(se);
    }

    private static AsyncMessage normalizeMessage(String protocol, String destination, AsyncMessage msg) {
        if (protocol.equals(msg.protocol()) && destination.equals(msg.destination())) {
            return msg;
        }
        return AsyncMessage.builder()
                .id(msg.id())
                .protocol(protocol)
                .destination(destination)
                .key(msg.key())
                .correlationId(msg.correlationId())
                .replyTo(msg.replyTo())
                .payload(msg.payload())
                .headers(msg.headers())
                .timestamp(msg.timestamp())
                .size(msg.size())
                .partition(msg.partition())
                .offset(msg.offset())
                .build();
    }

    public void setBrokers(MessageBroker testBroker, MessageBroker upstreamBroker) {
        this.testBroker = Objects.requireNonNull(testBroker, "testBroker must not be null");
        this.upstreamBroker = Objects.requireNonNull(upstreamBroker, "upstreamBroker must not be null");
        this.usingDefaultUpstreamBroker = false;
    }

    public MessageBroker getTestBroker() {
        return testBroker;
    }

    public MessageBroker getUpstreamBroker() {
        return upstreamBroker;
    }

    public StubMapping addMockStub(String payloadKeyword, String replyPayload) {
        return addMockStub(null, payloadKeyword, replyPayload);
    }

    public StubMapping addMockStub(String channel, String payloadKeyword, String replyPayload) {
        Objects.requireNonNull(payloadKeyword, "payloadKeyword must not be null");
        Objects.requireNonNull(replyPayload, "replyPayload must not be null");
        Map<String, Object> asyncMap = new LinkedHashMap<>();
        asyncMap.put("mode", "mock");
        asyncMap.put("protocol", "in-memory");
        if (!isBlank(channel)) {
            asyncMap.put("channel", channel);
        }
        StubMapping mapping = WireMock.post(WireMock.urlMatching("/__async/.*"))
                .withName("async-mock:" + payloadKeyword)
                .atPriority(InboundRoutingRules.DEFAULT_STUB_PRIORITY)
                .withRequestBody(WireMock.containing(payloadKeyword))
                .willReturn(WireMock.aResponse().withStatus(200).withBody(replyPayload))
                .withMetadata(Map.of("async", Collections.unmodifiableMap(asyncMap)))
                .build();
        stubStore.add(mapping);
        return mapping;
    }

    public StubMapping addBridgeRule(
            String name, int priority, String channelPattern, String proxyBroker, String proxyChannel) {
        if (isBlank(channelPattern)) {
            return null;
        }
        Pattern.compile(channelPattern);
        String safeName = Objects.requireNonNullElse(name, "BridgeRule");
        String safeBroker = Objects.requireNonNullElse(proxyBroker, "");
        String safeChannel = Objects.requireNonNullElse(proxyChannel, "");
        String upstreamTarget = "async://" + (safeBroker.isEmpty() ? "upstream" : safeBroker);
        Map<String, Object> asyncMap = Map.of(
                "mode", "proxy",
                "channelPattern", channelPattern,
                "proxyBroker", safeBroker,
                "proxyChannel", safeChannel);
        Map<String, Object> metaMap = Map.of("mode", "proxy", "async", asyncMap);
        StubMapping mapping = WireMock.any(WireMock.urlMatching("/__async/.*"))
                .withName(safeName)
                .atPriority(priority)
                .willReturn(WireMock.aResponse().proxiedFrom(upstreamTarget))
                .withMetadata(metaMap)
                .build();
        stubStore.add(mapping);
        return mapping;
    }

    public Thread subscribe(String channel, Consumer<AsyncMessage> consumer) {
        Objects.requireNonNull(channel, "channel must not be null");
        Objects.requireNonNull(consumer, "consumer must not be null");
        Thread t = Thread.ofVirtual()
                .name("async-subscriber-" + channel)
                .start(() -> runSubscriptionLoop(channel, consumer));
        activeSubscriptions.add(t);
        return t;
    }

    private void runSubscriptionLoop(String channel, Consumer<AsyncMessage> consumer) {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            AsyncMessage msg = testBroker.poll(channel);
            if (msg != null) {
                mediateInboundMessage(msg, false, "CONSUMED");
                invokeSubscriberSafely(channel, consumer, msg);
            } else if (!sleepQuietly(10)) {
                break;
            }
        }
    }

    private void invokeSubscriberSafely(String channel, Consumer<AsyncMessage> consumer, AsyncMessage msg) {
        try {
            consumer.accept(msg);
        } catch (Exception e) {
            LOG.error(
                    "[ASYNC-ENGINE] Subscriber error on channel {}: {}",
                    sanitizeForLog(channel),
                    sanitizeForLog(e.getMessage()),
                    e);
        }
    }

    private static boolean sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public boolean processInbound(String channel) {
        AsyncMessage msg = testBroker.poll(channel);
        if (msg == null) {
            return false;
        }
        mediateInboundMessage(msg, true, "ACKNOWLEDGED");
        return true;
    }

    private boolean mediateInboundMessage(
            AsyncMessage msg, boolean fallbackToDefaultUpstream, String defaultAckStatus) {
        String channel = Objects.requireNonNullElse(msg.destination(), "");
        messagesConsumed.incrementAndGet();
        ImmutableRequest syntheticRequest = AsyncServeEventMediation.buildSyntheticRequest(msg);

        for (StubMapping stub : findSortedAsyncStubs()) {
            AsyncMetadata meta = AsyncMetadata.from(stub.getMetadata()).orElseThrow();
            if (tryMediateWithStub(stub, meta, channel, msg, syntheticRequest)) {
                return true;
            }
        }
        if (fallbackToDefaultUpstream) {
            forwardUpstreamOrRecord502("default", channel, "", channel, msg, null);
            return true;
        }
        recordUnmatchedAck(msg, channel, defaultAckStatus);
        return false;
    }

    private List<StubMapping> findSortedAsyncStubs() {
        return stubStore
                .getAll()
                .filter(AsyncEngine::isActiveAsyncStub)
                .sorted(Comparator.comparingInt(AsyncEngine::stubPriority).thenComparingInt(AsyncEngine::stubModeOrder))
                .toList();
    }

    private static boolean isActiveAsyncStub(StubMapping stub) {
        return stub != null
                && (stub.getPriority() == null || stub.getPriority() <= InboundRoutingRules.MAX_ACTIVE_STUB_PRIORITY)
                && AsyncMetadata.from(stub.getMetadata()).isPresent();
    }

    private static int stubPriority(StubMapping stub) {
        return stub.getPriority() != null ? stub.getPriority() : InboundRoutingRules.DEFAULT_STUB_PRIORITY;
    }

    private static int stubModeOrder(StubMapping stub) {
        return AsyncMetadata.from(stub.getMetadata())
                .map(m -> m.mode() == AsyncMode.MOCK ? 0 : 1)
                .orElse(2);
    }

    private boolean tryMediateWithStub(
            StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg, ImmutableRequest syntheticRequest) {
        if (!isAsyncRoutableStub(stub, meta) || !matchesCommonCriteria(stub, meta, channel, msg, syntheticRequest)) {
            return false;
        }
        if (meta.mode() == AsyncMode.PROXY) {
            return tryMediateProxyStub(stub, meta, channel, msg);
        }
        if (matchesMockChannelAndUrl(stub, meta, channel, syntheticRequest)) {
            executeMockStub(stub, meta, channel, msg);
            return true;
        }
        return false;
    }

    private boolean tryMediateProxyStub(StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg) {
        Optional<String> targetChannelOpt = InboundRoutingRules.resolveProxyTargetChannel(
                channel, meta.channelPattern(), meta.channel(), meta.proxyChannel());
        if (targetChannelOpt.isEmpty()) {
            return false;
        }
        String targetChannel = targetChannelOpt.get();
        AsyncMessage forwarded = rewriteDestinationIfNeeded(msg, targetChannel);
        String ruleName = !isBlank(stub.getName()) ? stub.getName() : "BridgeRule";
        forwardUpstreamOrRecord502(ruleName, channel, meta.proxyBroker(), targetChannel, forwarded, stub);
        return true;
    }

    private static AsyncMessage rewriteDestinationIfNeeded(AsyncMessage msg, String targetChannel) {
        if (msg.destination().equals(targetChannel)) {
            return msg;
        }
        return AsyncMessage.builder()
                .id(msg.id())
                .correlationId(msg.correlationId())
                .replyTo(msg.replyTo())
                .destination(targetChannel)
                .protocol(msg.protocol())
                .key(msg.key())
                .payload(msg.payload())
                .headers(msg.headers())
                .timestamp(msg.timestamp())
                .build();
    }

    private void executeMockStub(StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg) {
        String replyBody = resolveMockReplyBody(stub, meta);
        int status = resolveMockStatus(stub);
        SyntheticRequestSpec spec = AsyncServeEventMediation.toRequestSpec(msg, channel);
        SyntheticMediationEnvelope envelope =
                new SyntheticMediationEnvelope(spec, new MediationOutcome.Direct(status, replyBody));
        recordServeEvent(AsyncServeEventMediation.buildServeEvent(envelope, stub));
        deliverMockReply(msg, replyBody);
        dispatchInboundTriggers(meta);
    }

    private static int resolveMockStatus(StubMapping stub) {
        return stub.getResponse() != null && stub.getResponse().getStatus() > 0
                ? stub.getResponse().getStatus()
                : 200;
    }

    private void recordUnmatchedAck(AsyncMessage msg, String channel, String defaultAckStatus) {
        String ackBody = InboundRoutingRules.formatAckBody(
                defaultAckStatus, Objects.requireNonNullElse(msg.protocol(), ""), channel);
        ServeEvent se = AsyncServeEventMediation.fromAsyncMessage(msg, 200, ackBody, null, null);
        recordServeEvent(se);
    }

    private void deliverMockReply(AsyncMessage requestMsg, String replyBody) {
        if (isBlank(requestMsg.replyTo())) {
            return;
        }
        String proto =
                InboundRoutingRules.normalizePublishProtocol(Objects.requireNonNullElse(requestMsg.protocol(), ""));
        Map<String, String> replyHeaders = new LinkedHashMap<>();
        if (!isBlank(requestMsg.correlationId())) {
            replyHeaders.put("x-correlation-id", requestMsg.correlationId());
        }
        AsyncMessage reply = AsyncMessage.builder()
                .protocol(proto)
                .key(requestMsg.key())
                .correlationId(requestMsg.correlationId())
                .destination(requestMsg.replyTo())
                .headers(replyHeaders)
                .payload(replyBody)
                .build();
        messagesProduced.incrementAndGet();
        if (!deliverViaAdapters(proto, requestMsg.replyTo(), reply)) {
            testBroker.send(requestMsg.replyTo(), reply);
        }
    }

    private boolean deliverViaAdapters(String proto, String destination, AsyncMessage reply) {
        for (DestinationProvider adapter : resolveAdapters(proto)) {
            if (adapter.publishMessage(destination, reply)) {
                return true;
            }
        }
        return false;
    }

    private void dispatchInboundTriggers(AsyncMetadata meta) {
        if (meta.feed() != null && "call-triggered".equalsIgnoreCase(meta.feed().trigger())) {
            for (AsyncFeedRecord rec : meta.feed().records()) {
                AsyncMessage feedMsg = AsyncMessage.builder()
                        .destination(meta.feed().destination())
                        .protocol(meta.feed().protocol())
                        .key(rec.key())
                        .payload(rec.payload())
                        .headers(rec.headers())
                        .build();
                String dest = meta.feed().destination();
                Thread.ofVirtual().name("async-inbound-feed-", 0).start(() -> publish(dest, feedMsg));
            }
        }
        for (AsyncProduceDirective directive : meta.produce()) {
            if (!directive.destination().isBlank()) {
                AsyncMessage produced = AsyncMessage.builder()
                        .destination(directive.destination())
                        .protocol(directive.protocol())
                        .key(directive.key())
                        .payload(directive.payload())
                        .headers(directive.headers())
                        .build();
                String dest = directive.destination();
                Thread.ofVirtual().name("async-inbound-produce-", 0).start(() -> publish(dest, produced));
            }
        }
    }

    private static boolean isAsyncRoutableStub(StubMapping stub, AsyncMetadata meta) {
        return meta.mode() == AsyncMode.PROXY
                || !meta.channel().isBlank()
                || !meta.channelPattern().isBlank()
                || isAsyncUrl(stub.getRequest());
    }

    private static boolean isAsyncUrl(RequestPattern req) {
        if (req == null) {
            return false;
        }
        return startsWithAsyncPrefix(req.getUrl())
                || startsWithAsyncPrefix(req.getUrlPath())
                || startsWithAsyncPrefix(req.getUrlPattern())
                || startsWithAsyncPrefix(req.getUrlPathPattern());
    }

    private static boolean startsWithAsyncPrefix(String url) {
        return url != null && InboundRoutingRules.isAsyncUrlPath(url);
    }

    private static boolean matchesCommonCriteria(
            StubMapping stub, AsyncMetadata meta, String channel, AsyncMessage msg, ImmutableRequest syntheticRequest) {
        if (!meta.channel().isBlank() && !meta.channel().equals(channel)) {
            return false;
        }
        RequestPattern req = stub.getRequest();
        return matchesRequestHeaders(req, syntheticRequest) && matchesRequestBody(req, msg.payload());
    }

    private static boolean matchesMockChannelAndUrl(
            StubMapping stub, AsyncMetadata meta, String channel, ImmutableRequest syntheticRequest) {
        if (!meta.channelPattern().isBlank() && !Pattern.matches(meta.channelPattern(), channel)) {
            return false;
        }
        if (!meta.channel().isBlank() || !meta.channelPattern().isBlank() || stub.getRequest() == null) {
            return true;
        }
        return matchesRequestUrl(stub.getRequest(), channel, syntheticRequest.getUrl());
    }

    private static boolean matchesRequestUrl(RequestPattern req, String channel, String syntheticUrl) {
        String exactUrl = req.getUrl() != null ? req.getUrl() : req.getUrlPath();
        if (exactUrl != null && !exactUrl.equals(syntheticUrl) && !exactUrl.equals("/__async/" + channel)) {
            return false;
        }
        String urlPattern = req.getUrlPattern() != null ? req.getUrlPattern() : req.getUrlPathPattern();
        return urlPattern == null || Pattern.matches(urlPattern, syntheticUrl);
    }

    private static boolean matchesRequestHeaders(RequestPattern req, ImmutableRequest syntheticRequest) {
        if (req == null || req.getHeaders() == null || req.getHeaders().isEmpty()) {
            return true;
        }
        for (Map.Entry<String, MultiValuePattern> entry : req.getHeaders().entrySet()) {
            HttpHeader header = syntheticRequest.header(entry.getKey());
            if (!entry.getValue().match(header).isExactMatch()) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesRequestBody(RequestPattern req, String payload) {
        List<ContentPattern<?>> bodyPatterns = req != null ? req.getBodyPatterns() : null;
        if (bodyPatterns == null || bodyPatterns.isEmpty()) {
            return true;
        }
        String safePayload = Objects.requireNonNullElse(payload, "");
        for (ContentPattern<?> pattern : bodyPatterns) {
            if (pattern instanceof StringValuePattern stringPattern
                    && !stringPattern.match(safePayload).isExactMatch()) {
                return false;
            }
        }
        return true;
    }

    private static String resolveMockReplyBody(StubMapping stub, AsyncMetadata meta) {
        if (stub.getResponse() != null && stub.getResponse().getBody() != null) {
            return stub.getResponse().getBody();
        }
        if (!meta.produce().isEmpty() && meta.produce().get(0).payload() != null) {
            return meta.produce().get(0).payload();
        }
        return "";
    }

    private void forwardUpstreamOrRecord502(
            String ruleName,
            String sourceChannel,
            String targetBroker,
            String targetChannel,
            AsyncMessage forwarded,
            StubMapping matchedStub) {
        UpstreamForwardPlan plan = InboundRoutingRules.planUpstreamForward(
                Objects.requireNonNullElse(targetBroker, ""), Objects.requireNonNullElse(targetChannel, ""));
        switch (plan) {
            case UpstreamForwardPlan.RejectUnreachable reject -> recordUpstream502(
                    ruleName, sourceChannel, reject, forwarded, matchedStub, reject.errorDetail());
            case UpstreamForwardPlan.Dispatch dispatch -> executeUpstreamDispatch(
                    ruleName, sourceChannel, dispatch, forwarded, matchedStub);
        }
    }

    private void executeUpstreamDispatch(
            String ruleName,
            String sourceChannel,
            UpstreamForwardPlan.Dispatch dispatch,
            AsyncMessage forwarded,
            StubMapping matchedStub) {
        try {
            MessageBroker resolvedBroker = resolveUpstreamBroker(dispatch.targetBroker());
            resolvedBroker.send(dispatch.targetChannel(), forwarded);
            messagesProxied.incrementAndGet();
            SyntheticRequestSpec spec = AsyncServeEventMediation.toRequestSpec(forwarded, sourceChannel);
            MediationOutcome outcome = new MediationOutcome.Bridged(
                    200, InboundRoutingRules.formatBridgedBody(dispatch.targetChannel()), dispatch.proxiedTarget());
            recordServeEvent(AsyncServeEventMediation.buildServeEvent(
                    new SyntheticMediationEnvelope(spec, outcome), matchedStub));
        } catch (RuntimeException e) {
            String safeErr = Objects.toString(e.getMessage(), e.getClass().getSimpleName())
                    .replaceAll("[\r\n\"]", "");
            recordUpstream502(ruleName, sourceChannel, dispatch, forwarded, matchedStub, safeErr);
        }
    }

    private MessageBroker resolveUpstreamBroker(String targetBroker) {
        if (isBlank(targetBroker)) {
            return upstreamBroker;
        }
        Optional<MessageBroker> registered = findRegisteredBroker(targetBroker);
        if (registered.isPresent()) {
            return registered.get();
        }
        if (usingDefaultUpstreamBroker) {
            throw new IllegalStateException(
                    "Unknown proxyBroker '" + sanitizeForLog(targetBroker) + "': not found in AsyncBrokerRegistry");
        }
        return upstreamBroker;
    }

    private Optional<MessageBroker> findRegisteredBroker(String targetBroker) {
        AsyncBrokerRegistry registry = brokerRegistry;
        if (registry == null) {
            return Optional.empty();
        }
        Optional<MessageBroker> byId = registry.getOrCreateBroker(targetBroker);
        if (byId.isPresent()) {
            return byId;
        }
        for (BrokerConnection conn : registry.listConnections()) {
            if (targetBroker.equals(conn.name()) || targetBroker.equals(conn.endpoint())) {
                Optional<MessageBroker> byAlias = registry.getOrCreateBroker(conn.id());
                if (byAlias.isPresent()) {
                    return byAlias;
                }
            }
        }
        return Optional.empty();
    }

    private void recordUpstream502(
            String ruleName,
            String sourceChannel,
            UpstreamForwardPlan plan,
            AsyncMessage msg,
            StubMapping matchedStub,
            String errorDetail) {
        String errorBody =
                InboundRoutingRules.formatProxyErrorBody(plan.targetChannel(), plan.brokerLabel(), errorDetail);
        SyntheticRequestSpec spec = AsyncServeEventMediation.toRequestSpec(msg, sourceChannel);
        MediationOutcome outcome = MediationOutcome.ProxyError.badGateway(plan.proxiedTarget(), errorDetail, errorBody);
        recordServeEvent(
                AsyncServeEventMediation.buildServeEvent(new SyntheticMediationEnvelope(spec, outcome), matchedStub));
        proxyErrors.incrementAndGet();
        LOG.error(
                "[ASYNC-PROXY-ERROR] Bridge [{}] failed forwarding [{}] to [{}]: {}",
                sanitizeForLog(ruleName),
                sanitizeForLog(plan.targetChannel()),
                sanitizeForLog(plan.brokerLabel()),
                sanitizeForLog(errorDetail));
    }

    public boolean processOutboundReply(String replyChannel, String originalMatchKeyword) {
        AsyncMessage reply = upstreamBroker.poll(replyChannel);
        if (reply == null) {
            return false;
        }
        if (!isBlank(originalMatchKeyword)) {
            harvestReplyStub(originalMatchKeyword, reply);
        }
        messagesConsumed.incrementAndGet();
        ServeEvent se = AsyncServeEventMediation.fromAsyncMessage(
                reply, 200, InboundRoutingRules.formatReplyForwardedBody(replyChannel), null, null);
        recordServeEvent(se);
        testBroker.send(replyChannel, reply);
        return true;
    }

    private void harvestReplyStub(String originalMatchKeyword, AsyncMessage reply) {
        String stubName = "async-harvested:" + originalMatchKeyword;
        stubStore
                .getAll()
                .filter(s -> s != null && stubName.equals(s.getName()))
                .toList()
                .forEach(stubStore::remove);
        StubMapping harvested = WireMock.post(WireMock.urlMatching("/__async/.*"))
                .withName(stubName)
                .atPriority(InboundRoutingRules.DEFAULT_STUB_PRIORITY)
                .withRequestBody(WireMock.containing(originalMatchKeyword))
                .willReturn(
                        WireMock.aResponse().withStatus(200).withBody(Objects.requireNonNullElse(reply.payload(), "")))
                .withMetadata(Map.of(
                        "async", Map.of("mode", "mock", "harvested", true, "matchKeyword", originalMatchKeyword)))
                .build();
        stubStore.add(harvested);
    }

    public long getMessagesConsumed() {
        return messagesConsumed.get();
    }

    public long getMessagesProduced() {
        return messagesProduced.get();
    }

    public long getMessagesProxied() {
        return messagesProxied.get();
    }

    public long getProxyErrors() {
        return proxyErrors.get();
    }

    public void incrementConsumed() {
        messagesConsumed.incrementAndGet();
    }

    public void incrementProduced() {
        messagesProduced.incrementAndGet();
    }

    public void incrementProxied() {
        messagesProxied.incrementAndGet();
    }

    public void reset() {
        running.set(false);
        for (Thread t : activeSubscriptions) {
            t.interrupt();
        }
        activeSubscriptions.clear();
        running.set(true);

        messagesConsumed.set(0);
        messagesProduced.set(0);
        messagesProxied.set(0);
        proxyErrors.set(0);
        destinationPublishers.clear();
        if (usingInternalStubStore) {
            stubStore.clear();
        }
        testBroker = new InMemoryMessageBroker("default-test-broker");
        upstreamBroker = new InMemoryMessageBroker("default-upstream-broker");
        usingDefaultUpstreamBroker = true;
        stopKafkaSink();
        stopAmqpServer();
    }

    @Override
    public void close() {
        running.set(false);
        for (Thread t : activeSubscriptions) {
            t.interrupt();
        }
        activeSubscriptions.clear();
        stopKafkaSink();
        stopAmqpServer();
        closeBrokerQuietly(testBroker);
        closeBrokerQuietly(upstreamBroker);
        AsyncBrokerRegistry registry = brokerRegistry;
        if (registry != null) {
            registry.close();
        }
    }

    private static void closeBrokerQuietly(MessageBroker broker) {
        if (broker instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                LOG.debug("[ASYNC-ENGINE] Error closing message broker: {}", sanitizeForLog(e.getMessage()));
            }
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String sanitizeForLog(String value) {
        return Objects.toString(value, "").replaceAll("[\r\n]", "");
    }
}
