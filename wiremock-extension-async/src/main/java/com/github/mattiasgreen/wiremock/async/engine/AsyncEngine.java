package com.github.mattiasgreen.wiremock.async.engine;

import com.github.mattiasgreen.wiremock.async.bridge.InMemoryMessageBroker;
import com.github.mattiasgreen.wiremock.async.bridge.MessageBroker;
import com.github.mattiasgreen.wiremock.async.connection.AsyncBrokerRegistry;
import com.github.mattiasgreen.wiremock.async.core.InboundRoutingRules;
import com.github.mattiasgreen.wiremock.async.destination.AmqpServerDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.destination.DestinationProvider;
import com.github.mattiasgreen.wiremock.async.destination.InMemoryDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.destination.KafkaWireSinkDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaProduceRecord;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaWireSink;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.tomakehurst.wiremock.store.InMemoryStubMappingStore;
import com.github.tomakehurst.wiremock.store.StubMappingStore;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deep asynchronous messaging engine unifying in-process Kafka wire sinks,
 * AMQP 1.0 servers, queue bridging, priority wildcard routing, offline stub harvesting,
 * authentic WireMock {@link ServeEvent} journaling, and 4-pillar 502 failure troubleshooting.
 */
public class AsyncEngine implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncEngine.class);

    private final AtomicLong messagesConsumed = new AtomicLong(0);
    private final AtomicLong messagesProduced = new AtomicLong(0);
    private final AtomicLong messagesProxied = new AtomicLong(0);
    private final AtomicLong proxyErrors = new AtomicLong(0);

    private final AsyncDestinationCoordinator destinations;
    private final AsyncInboundMediator inboundMediator;
    private final AsyncWireServerCoordinator wireServers;
    private final List<Thread> activeSubscriptions = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(true);

    private volatile StubMappingStore stubStore = new InMemoryStubMappingStore();
    private volatile boolean usingInternalStubStore = true;
    private volatile Consumer<ServeEvent> journalConsumer;
    private volatile MessageBroker testBroker;
    private volatile MessageBroker upstreamBroker;
    private volatile boolean usingDefaultUpstreamBroker = true;
    private volatile AsyncBrokerRegistry brokerRegistry;

    private AsyncEngine(AsyncBrokerRegistry brokerRegistry) {
        this.testBroker = new InMemoryMessageBroker("default-test-broker");
        this.upstreamBroker = new InMemoryMessageBroker("default-upstream-broker");
        this.brokerRegistry = Objects.requireNonNull(brokerRegistry, "brokerRegistry must not be null");
        List<DestinationProvider> builtIn = List.of(
                new InMemoryDestinationAdapter(() -> this.testBroker),
                new KafkaWireSinkDestinationAdapter(this::currentKafkaSink),
                new AmqpServerDestinationAdapter(this::currentAmqpServer));
        this.destinations = new AsyncDestinationCoordinator(builtIn, () -> this.brokerRegistry);
        this.inboundMediator = new AsyncInboundMediator(this, this.destinations);
        this.wireServers = new AsyncWireServerCoordinator(this, this.inboundMediator);
    }

    private KafkaWireSink currentKafkaSink() {
        return wireServers.getKafkaSink();
    }

    private com.github.mattiasgreen.wiremock.async.amqp.AmqpServer currentAmqpServer() {
        return wireServers.getAmqpServer();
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
        destinations.setExtensionProvidersSupplier(supplier);
    }

    public void setJournalConsumer(Consumer<ServeEvent> consumer) {
        this.journalConsumer = consumer;
    }

    public Consumer<ServeEvent> getJournalConsumer() {
        return journalConsumer;
    }

    void recordServeEvent(ServeEvent event) {
        Consumer<ServeEvent> consumer = journalConsumer;
        if (event == null || consumer == null) {
            return;
        }
        try {
            consumer.accept(event);
        } catch (Exception e) {
            LOG.error(
                    "[ASYNC-ENGINE] Failed to record ServeEvent in journal consumer: {}",
                    sanitizeForLog(e.getMessage()));
        }
    }

    public void startKafkaSink(int port, Consumer<KafkaProduceRecord> recordConsumer) throws InterruptedException {
        wireServers.startKafkaSink(port, recordConsumer);
    }

    public void stopKafkaSink() {
        wireServers.stopKafkaSink();
    }

    public boolean isKafkaSinkRunning() {
        return wireServers.isKafkaSinkRunning();
    }

    public int getKafkaSinkPort() {
        return wireServers.getKafkaSinkPort();
    }

    public void stageKafkaFeed(KafkaProduceRecord record) {
        wireServers.stageKafkaFeed(record);
    }

    public void startAmqpServer(int port) throws InterruptedException {
        wireServers.startAmqpServer(port, null);
    }

    public void startAmqpServer(int port, Consumer<AsyncMessage> messageConsumer) throws InterruptedException {
        wireServers.startAmqpServer(port, messageConsumer);
    }

    public void stopAmqpServer() {
        wireServers.stopAmqpServer();
    }

    public boolean isAmqpServerRunning() {
        return wireServers.isAmqpServerRunning();
    }

    public int getAmqpServerPort() {
        return wireServers.getAmqpServerPort();
    }

    public void stageAmqpFeed(String queue, AsyncMessage message) {
        wireServers.stageAmqpFeed(queue, message);
    }

    public void registerDestinationProvider(DestinationProvider provider) {
        destinations.registerDestinationProvider(provider);
    }

    public Optional<DestinationProvider> getDestinationProvider(String protocol) {
        return destinations.getDestinationProvider(protocol);
    }

    public List<AsyncDestination> listAllDestinations() {
        return destinations.listAllDestinations();
    }

    public List<AsyncMessage> peekMessages(String protocol, String destination, int limit) {
        return destinations.peekMessages(protocol, destination, limit);
    }

    public boolean deleteMessage(String protocol, String destination, String messageId) {
        return destinations.deleteMessage(protocol, destination, messageId);
    }

    public void purgeDestination(String protocol, String destination) {
        destinations.purgeDestination(protocol, destination);
    }

    public boolean publishMessage(String protocol, String destination, AsyncMessage msg) {
        if (protocol == null || isBlank(destination) || msg == null) {
            return false;
        }
        String proto = InboundRoutingRules.normalizePublishProtocol(protocol);
        AsyncMessage canonical = AsyncDestinationCoordinator.normalizeMessage(proto, destination, msg);
        boolean published = destinations.dispatchToAdaptersAndPublishers(proto, destination, canonical);
        if (published) {
            recordPublishedEvent(destination, canonical);
        }
        return published;
    }

    public void registerPublisher(String destination, BiConsumer<String, AsyncMessage> publisher) {
        destinations.registerPublisher(destination, publisher);
    }

    public void publish(String destination, AsyncMessage message) {
        if (isBlank(destination) || message == null) {
            return;
        }
        String proto = InboundRoutingRules.normalizePublishProtocol(Objects.requireNonNullElse(message.protocol(), ""));
        if (!publishMessage(proto, destination, message)) {
            String fallbackProto = !isBlank(message.protocol()) ? message.protocol() : "in-memory";
            AsyncMessage fallback = AsyncDestinationCoordinator.normalizeMessage(fallbackProto, destination, message);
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

    public void setBrokers(MessageBroker testBroker, MessageBroker upstreamBroker) {
        this.testBroker = Objects.requireNonNull(testBroker, "testBroker must not be null");
        this.upstreamBroker = Objects.requireNonNull(upstreamBroker, "upstreamBroker must not be null");
        this.usingDefaultUpstreamBroker = false;
    }

    boolean isUsingDefaultUpstreamBroker() {
        return usingDefaultUpstreamBroker;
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
        return AsyncStubMatcher.addMockStub(stubStore, channel, payloadKeyword, replyPayload);
    }

    public StubMapping addBridgeRule(
            String name, int priority, String channelPattern, String proxyBroker, String proxyChannel) {
        return AsyncStubMatcher.addBridgeRule(stubStore, name, priority, channelPattern, proxyBroker, proxyChannel);
    }

    public Thread subscribe(String channel, Consumer<AsyncMessage> consumer) {
        Objects.requireNonNull(channel, "channel must not be null");
        Objects.requireNonNull(consumer, "consumer must not be null");
        Thread t = Thread.ofVirtual()
                .name("async-subscriber-" + channel)
                .start(() -> inboundMediator.runSubscriptionLoop(channel, consumer, running));
        activeSubscriptions.add(t);
        return t;
    }

    public boolean processInbound(String channel) {
        AsyncMessage msg = testBroker.poll(channel);
        if (msg == null) {
            return false;
        }
        inboundMediator.mediateInboundMessage(msg, true, "ACKNOWLEDGED");
        return true;
    }

    public boolean processOutboundReply(String replyChannel, String originalMatchKeyword) {
        AsyncMessage reply = upstreamBroker.poll(replyChannel);
        if (reply == null) {
            return false;
        }
        if (!isBlank(originalMatchKeyword)) {
            AsyncStubMatcher.harvestReplyStub(stubStore, originalMatchKeyword, reply);
        }
        messagesConsumed.incrementAndGet();
        ServeEvent se = AsyncServeEventMediation.fromAsyncMessage(
                reply, 200, InboundRoutingRules.formatReplyForwardedBody(replyChannel), null, null);
        recordServeEvent(se);
        testBroker.send(replyChannel, reply);
        return true;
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

    void incrementProxyErrors() {
        proxyErrors.incrementAndGet();
    }

    public void reset() {
        running.set(false);
        interruptSubscriptions();
        running.set(true);

        messagesConsumed.set(0);
        messagesProduced.set(0);
        messagesProxied.set(0);
        proxyErrors.set(0);
        destinations.clearPublishers();
        if (usingInternalStubStore) {
            stubStore.clear();
        }
        MessageBroker oldTest = testBroker;
        MessageBroker oldUpstream = upstreamBroker;
        testBroker = new InMemoryMessageBroker("default-test-broker");
        upstreamBroker = new InMemoryMessageBroker("default-upstream-broker");
        usingDefaultUpstreamBroker = true;
        closeBrokerQuietly(oldTest);
        closeBrokerQuietly(oldUpstream);
        stopKafkaSink();
        stopAmqpServer();
    }

    @Override
    public void close() {
        running.set(false);
        interruptSubscriptions();
        stopKafkaSink();
        stopAmqpServer();
        closeBrokerQuietly(testBroker);
        closeBrokerQuietly(upstreamBroker);
        AsyncBrokerRegistry registry = brokerRegistry;
        if (registry != null) {
            registry.close();
        }
    }

    private void interruptSubscriptions() {
        for (Thread t : activeSubscriptions) {
            t.interrupt();
        }
        activeSubscriptions.clear();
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
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }
}
