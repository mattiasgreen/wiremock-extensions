package com.github.mattiasgreen.wiremock.async.connection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.async.amqp.AmqpMessageBroker;
import com.github.mattiasgreen.wiremock.async.bridge.MessageBroker;
import com.github.mattiasgreen.wiremock.async.core.BrokerConfigRules;
import com.github.mattiasgreen.wiremock.async.core.BrokerPoolTransition;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.kafka.KafkaMessageBroker;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe centralized registry for asynchronous broker connections.
 * Ingests single connection descriptors or batch JSON arrays with upsert semantics,
 * and delegates secret masking and pool transitions to pure core rules.
 */
public final class AsyncBrokerRegistry implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncBrokerRegistry.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record PooledBroker(BrokerConnection connection, MessageBroker broker) {}

    private final Map<String, BrokerConnection> connections = new ConcurrentHashMap<>();
    private final Map<String, PooledBroker> pooledBrokers = new ConcurrentHashMap<>();
    private final Map<String, Function<BrokerConnection, MessageBroker>> brokerFactories = new ConcurrentHashMap<>();

    private AsyncBrokerRegistry() {
        registerBrokerFactory("kafka", conn -> {
            BrokerConnection resolved = conn.resolveWithEnv();
            return new KafkaMessageBroker(resolved.id(), resolved.endpoint(), resolved.properties());
        });
        registerBrokerFactory("amqp", conn -> {
            BrokerConnection resolved = conn.resolveWithEnv();
            String uri = BrokerConfigRules.buildAmqpUri(resolved.endpoint(), resolved.properties());
            return new AmqpMessageBroker(resolved.id(), uri, resolved.properties());
        });
        registerOptionalIbmMqFactory();
    }

    private void registerOptionalIbmMqFactory() {
        try {
            Class.forName("com.ibm.mq.jms.MQConnectionFactory");
            Class<?> brokerCls = Class.forName("com.github.mattiasgreen.wiremock.async.ibmmq.IbmMqMessageBroker");
            Constructor<?> ctor = brokerCls.getDeclaredConstructor(BrokerConnection.class);
            registerBrokerFactory("ibmmq", conn -> instantiateIbmMqBroker(ctor, conn));
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // Optional IBM MQ client library not in classpath
        }
    }

    private static MessageBroker instantiateIbmMqBroker(Constructor<?> ctor, BrokerConnection conn) {
        try {
            return (MessageBroker) ctor.newInstance(conn);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Failed to instantiate IbmMqMessageBroker", e);
        }
    }

    public static AsyncBrokerRegistry create() {
        return new AsyncBrokerRegistry();
    }

    public static AsyncBrokerRegistry createForTest() {
        return create();
    }

    public void registerBrokerFactory(String protocol, Function<BrokerConnection, MessageBroker> factory) {
        Objects.requireNonNull(protocol, "protocol must not be null");
        Objects.requireNonNull(factory, "factory must not be null");
        brokerFactories.put(protocol.toLowerCase(Locale.ROOT), factory);
    }

    public void reset() {
        connections.clear();
        clearPools();
    }

    public void register(BrokerConnection connection) {
        Objects.requireNonNull(connection, "connection must not be null");
        connections.put(connection.id(), connection);
        evictAndCloseBroker(connection.id());
        String safeId = sanitizeLog(connection.id());
        String safeProto = sanitizeLog(connection.protocol());
        LOG.info("[ASYNC-REGISTRY] Registered broker connection [{}] ({})", safeId, safeProto);
    }

    public Optional<BrokerConnection> getConnection(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(connections.get(id));
    }

    public Optional<MessageBroker> getOrCreateBroker(String connectionId) {
        if (connectionId == null) {
            return Optional.empty();
        }
        BrokerConnection current = connections.get(connectionId);
        if (!hasValidEndpoint(current)) {
            return Optional.empty();
        }
        PooledBroker fast = pooledBrokers.get(connectionId);
        if (fast != null && fast.connection().equals(current)) {
            return Optional.of(fast.broker());
        }
        AtomicReference<MessageBroker> evicted = new AtomicReference<>();
        PooledBroker resolved =
                pooledBrokers.compute(connectionId, (id, existing) -> reconcilePooledBroker(id, existing, evicted));
        MessageBroker toClose = evicted.get();
        if (toClose != null) {
            closeBrokerQuietly(connectionId, toClose);
        }
        return resolved != null ? Optional.of(resolved.broker()) : Optional.empty();
    }

    private PooledBroker reconcilePooledBroker(
            String id, PooledBroker existing, AtomicReference<MessageBroker> evicted) {
        BrokerConnection latest = connections.get(id);
        boolean valid = hasValidEndpoint(latest);
        boolean hasExisting = existing != null;
        boolean matches = valid && hasExisting && existing.connection().equals(latest);
        Function<BrokerConnection, MessageBroker> factory =
                valid ? brokerFactories.get(latest.protocol().toLowerCase(Locale.ROOT)) : null;

        BrokerPoolTransition transition = BrokerPoolTransition.decide(valid, hasExisting, matches, factory != null);
        return switch (transition) {
            case BrokerPoolTransition.KeepExisting ignored -> existing;
            case BrokerPoolTransition.EvictOnly ignored -> {
                if (existing != null) {
                    evicted.set(existing.broker());
                }
                yield null;
            }
            case BrokerPoolTransition.CreateOrReplace create -> {
                if (create.closeExisting() && existing != null) {
                    evicted.set(existing.broker());
                }
                MessageBroker created = factory.apply(latest);
                yield created != null ? new PooledBroker(latest, created) : null;
            }
        };
    }

    private static boolean hasValidEndpoint(BrokerConnection connection) {
        return connection != null && !connection.endpoint().isBlank();
    }

    public Map<BrokerConnection, MessageBroker> getOrCreateBrokersByProtocol(String protocol) {
        if (protocol == null) {
            return Collections.emptyMap();
        }
        String target = protocol.toLowerCase(Locale.ROOT);
        Map<BrokerConnection, MessageBroker> result = new LinkedHashMap<>();
        for (BrokerConnection conn : connections.values()) {
            if (target.equals(conn.protocol().toLowerCase(Locale.ROOT))) {
                getOrCreateBroker(conn.id()).ifPresent(broker -> result.put(conn.resolveWithEnv(), broker));
            }
        }
        return Collections.unmodifiableMap(result);
    }

    public List<AsyncDestination> discoverDestinations(String protocol) {
        List<AsyncDestination> result = new ArrayList<>();
        for (MessageBroker broker : getOrCreateBrokersByProtocol(protocol).values()) {
            result.addAll(broker.discoverDestinations());
        }
        return Collections.unmodifiableList(result);
    }

    public List<MessageBroker> resolveTargetBrokers(String protocol, String destination) {
        Collection<MessageBroker> brokers =
                getOrCreateBrokersByProtocol(protocol).values();
        if (brokers.isEmpty()) {
            return Collections.emptyList();
        }
        if (destination == null || destination.isBlank()) {
            return List.copyOf(brokers);
        }
        List<MessageBroker> owned = findBrokersOwning(brokers, destination);
        if (!owned.isEmpty()) {
            return Collections.unmodifiableList(owned);
        }
        if (brokers.size() > 1) {
            Optional<MessageBroker> discovered = findBrokerDiscovering(brokers, destination);
            if (discovered.isPresent()) {
                return List.of(discovered.get());
            }
        }
        return List.copyOf(brokers);
    }

    private static List<MessageBroker> findBrokersOwning(Collection<MessageBroker> brokers, String destination) {
        List<MessageBroker> owned = new ArrayList<>();
        for (MessageBroker broker : brokers) {
            if (broker.ownsDestination(destination)) {
                owned.add(broker);
            }
        }
        return owned;
    }

    private static Optional<MessageBroker> findBrokerDiscovering(
            Collection<MessageBroker> brokers, String destination) {
        for (MessageBroker broker : brokers) {
            if (brokerHasDestination(broker, destination)) {
                return Optional.of(broker);
            }
        }
        return Optional.empty();
    }

    private static boolean brokerHasDestination(MessageBroker broker, String destination) {
        for (AsyncDestination dest : broker.discoverDestinations()) {
            if (destination.equals(dest.name())) {
                return true;
            }
        }
        return false;
    }

    public List<BrokerConnection> listConnections() {
        return List.copyOf(connections.values());
    }

    public boolean remove(String id) {
        if (id == null) {
            return false;
        }
        boolean removed = connections.remove(id) != null;
        evictAndCloseBroker(id);
        return removed;
    }

    public void clear() {
        connections.clear();
        clearPools();
    }

    @Override
    public void close() {
        clearPools();
    }

    private void clearPools() {
        for (String id : new ArrayList<>(pooledBrokers.keySet())) {
            evictAndCloseBroker(id);
        }
    }

    private void evictAndCloseBroker(String id) {
        PooledBroker removed = pooledBrokers.remove(id);
        if (removed != null) {
            closeBrokerQuietly(id, removed.broker());
        }
    }

    private void closeBrokerQuietly(String id, MessageBroker broker) {
        if (broker instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                LOG.debug(
                        "[ASYNC-REGISTRY] Error closing pooled broker [{}]: {}",
                        sanitizeLog(id),
                        sanitizeLog(e.getMessage()));
            }
        }
    }

    /**
     * Parses a single connection node or a collection of nodes and registers them with upsert semantics.
     *
     * @param root JSON node containing a single connection or an array/envelope
     * @return list of registered/updated connections
     */
    public List<BrokerConnection> registerFromJson(JsonNode root) {
        List<BrokerConnection> parsed = BrokerConnectionJsonParser.parseAll(root);
        for (BrokerConnection conn : parsed) {
            register(conn);
        }
        return parsed;
    }

    /**
     * Loads declarative broker connections from a JSON input stream.
     * Operates purely in-memory with zero file writes.
     */
    public void loadDeclarative(InputStream inputStream) {
        if (inputStream == null) {
            return;
        }
        try {
            JsonNode root = MAPPER.readTree(inputStream);
            registerFromJson(root);
        } catch (Exception e) {
            String sanitized = sanitizeLog(e.getMessage());
            LOG.error("[ASYNC-REGISTRY] Failed to parse declarative connections: {}", sanitized);
            throw new IllegalArgumentException("Invalid declarative connections JSON: " + sanitized, e);
        }
    }

    /**
     * Exports connection details with sensitive secrets masked for Web Console UI presentation.
     * Declarative environment variable references (${VAR_NAME}) are preserved verbatim.
     */
    public Map<String, Object> exportSanitized(String id) {
        BrokerConnection conn = connections.get(id);
        if (conn == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", conn.id());
        map.put("protocol", conn.protocol());
        map.put("name", conn.name());
        map.put("endpoint", BrokerConfigRules.maskEndpointUri(conn.endpoint()));
        map.put("properties", new LinkedHashMap<>(BrokerConfigRules.maskSensitiveProperties(conn.properties())));
        map.put("status", "HEALTHY");
        return map;
    }

    public List<Map<String, Object>> listSanitized() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (BrokerConnection conn : connections.values()) {
            result.add(exportSanitized(conn.id()));
        }
        return Collections.unmodifiableList(result);
    }

    private static String sanitizeLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }
}
