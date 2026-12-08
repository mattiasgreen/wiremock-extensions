package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.async.connection.AsyncBrokerRegistry;
import com.github.mattiasgreen.wiremock.async.connection.BrokerConnection;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.destination.DestinationProvider;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.mattiasgreen.wiremock.casual.core.CasualEndpointUri;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Typed {@link DestinationProvider} for Casual XATMI queues, unifying local {@link CasualQueueStore}
 * inspection with remote {@link CasualRemoteQueueInspector} lookups behind the explicit port seam.
 */
public class CasualDestinationProvider implements DestinationProvider {

    private static final int DEFAULT_REMOTE_PEEK_LIMIT = 50;

    private final Supplier<Optional<CasualQueueStore>> localStoreSupplier;
    private final Supplier<Optional<AsyncBrokerRegistry>> brokerRegistrySupplier;

    public CasualDestinationProvider(Supplier<Optional<CasualQueueStore>> localStoreSupplier) {
        this(localStoreSupplier, Optional::empty);
    }

    public CasualDestinationProvider(
            Supplier<Optional<CasualQueueStore>> localStoreSupplier, AsyncBrokerRegistry brokerRegistry) {
        this(localStoreSupplier, supplyFixedRegistry(brokerRegistry));
    }

    public CasualDestinationProvider(
            Supplier<Optional<CasualQueueStore>> localStoreSupplier,
            Supplier<Optional<AsyncBrokerRegistry>> brokerRegistrySupplier) {
        this.localStoreSupplier = Objects.requireNonNull(localStoreSupplier, "localStoreSupplier must not be null");
        this.brokerRegistrySupplier =
                Objects.requireNonNull(brokerRegistrySupplier, "brokerRegistrySupplier must not be null");
    }

    private static Supplier<Optional<AsyncBrokerRegistry>> supplyFixedRegistry(AsyncBrokerRegistry brokerRegistry) {
        Objects.requireNonNull(brokerRegistry, "brokerRegistry must not be null");
        return () -> Optional.of(brokerRegistry);
    }

    @Override
    public String getProtocol() {
        return "casual";
    }

    @Override
    public List<AsyncDestination> listDestinations() {
        List<AsyncDestination> list = new ArrayList<>();
        localStoreSupplier.get().ifPresent(store -> appendLocalDestinations(list, store));
        for (BrokerConnection conn : listRemoteCasualConnections()) {
            appendRemoteDestinations(list, conn);
        }
        return Collections.unmodifiableList(list);
    }

    @Override
    public List<AsyncMessage> peekMessages(String destination, int limit) {
        if (destination == null || destination.isBlank()) {
            return Collections.emptyList();
        }
        List<AsyncMessage> result = new ArrayList<>();
        localStoreSupplier.get().ifPresent(store -> appendLocalMessages(result, store, destination, limit));
        appendRemoteMessages(result, destination, limit);
        return Collections.unmodifiableList(result);
    }

    @Override
    public boolean deleteMessage(String destination, String messageId) {
        if (destination == null || messageId == null) {
            return false;
        }
        Optional<CasualQueueStore> storeOpt = localStoreSupplier.get();
        if (storeOpt.isEmpty()) {
            return false;
        }
        try {
            return storeOpt.get().deleteMessage(destination, UUID.fromString(messageId));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    @Override
    public void purgeDestination(String destination) {
        if (destination == null || destination.isBlank()) {
            return;
        }
        localStoreSupplier.get().ifPresent(store -> store.purgeQueue(destination));
        for (BrokerConnection conn : listRemoteCasualConnections()) {
            purgeRemoteDestination(conn, destination);
        }
    }

    @Override
    public boolean publishMessage(String destination, AsyncMessage message) {
        if (destination == null || destination.isBlank() || message == null) {
            return false;
        }
        Optional<CasualQueueStore> storeOpt = localStoreSupplier.get();
        if (storeOpt.isEmpty()) {
            return false;
        }
        UUID id = parseUuidOrNull(message.id());
        String bufferType =
                message.headers() != null ? message.headers().getOrDefault("X-Casual-Buffer-Type", "JSON") : "JSON";
        var buffer = CasualBufferUtils.wrapPayload(bufferType, Objects.requireNonNullElse(message.payload(), ""));
        storeOpt.get().enqueueDirect(destination, id, message.correlationId(), message.replyTo(), buffer);
        return true;
    }

    private static void appendLocalDestinations(List<AsyncDestination> list, CasualQueueStore store) {
        for (String q : store.listQueues()) {
            list.add(new AsyncDestination(
                    "casual:" + q,
                    "casual",
                    q,
                    "local-casual-gateway",
                    store.getQueueSize(q),
                    Map.of("dlq", q.endsWith(".error"))));
        }
    }

    private static void appendRemoteDestinations(List<AsyncDestination> list, BrokerConnection conn) {
        String rawQueues = conn.properties().getOrDefault("queues", "");
        if (rawQueues.isBlank()) {
            return;
        }
        for (String token : rawQueues.split(",")) {
            String q = token.trim();
            if (!q.isEmpty()) {
                list.add(new AsyncDestination(
                        "casual:" + conn.id() + ":" + q,
                        "casual",
                        q,
                        conn.id(),
                        0,
                        Map.of("discovery", "CONFIGURED", "dlq", q.endsWith(".error"))));
            }
        }
    }

    private static void appendLocalMessages(
            List<AsyncMessage> result, CasualQueueStore store, String destination, int limit) {
        List<CasualQueueStore.StoredMessage> messages = store.peekMessages(destination);
        int max = limit > 0 ? Math.min(limit, messages.size()) : messages.size();
        for (int i = 0; i < max; i++) {
            result.add(toAsyncMessage(destination, messages.get(i)));
        }
    }

    private void appendRemoteMessages(List<AsyncMessage> result, String destination, int limit) {
        int maxRemote = limit > 0 ? limit : DEFAULT_REMOTE_PEEK_LIMIT;
        for (BrokerConnection conn : listRemoteCasualConnections()) {
            if (isLimitReached(result, limit)) {
                break;
            }
            peekFromRemoteConnection(result, conn, destination, maxRemote, limit);
        }
    }

    private static void peekFromRemoteConnection(
            List<AsyncMessage> result, BrokerConnection conn, String destination, int maxRemote, int limit) {
        CasualClient client = createClient(conn);
        if (client == null) {
            return;
        }
        try (client) {
            CasualRemoteQueueInspector inspector = new CasualRemoteQueueInspector(client);
            for (CasualRemoteMessage rm : inspector.peekMessages(destination, maxRemote)) {
                result.add(toAsyncMessage(destination, rm));
                if (isLimitReached(result, limit)) {
                    break;
                }
            }
        }
    }

    private static void purgeRemoteDestination(BrokerConnection conn, String destination) {
        CasualClient client = createClient(conn);
        if (client == null) {
            return;
        }
        try (client) {
            new CasualRemoteQueueInspector(client).purgeQueue(destination);
        }
    }

    private static AsyncMessage toAsyncMessage(String destination, CasualQueueStore.StoredMessage sm) {
        String payload = sm.getPayload() != null ? CasualBufferUtils.extractPayload(sm.getPayload()) : "";
        String bufType = sm.getPayload() != null ? sm.getPayload().getType() : "JSON";
        return AsyncMessage.builder()
                .id(sm.getId().toString())
                .protocol("casual")
                .destination(destination)
                .correlationId(sm.getCorrelationInformation())
                .replyTo(sm.getReplyQueue())
                .timestamp(sm.getTimestamp() != null ? sm.getTimestamp() : Instant.now())
                .headers(Map.of("X-Casual-Buffer-Type", bufType))
                .payload(payload)
                .build();
    }

    private static AsyncMessage toAsyncMessage(String destination, CasualRemoteMessage rm) {
        String id = rm.id() != null ? rm.id().toString() : UUID.randomUUID().toString();
        String bufType = Objects.requireNonNullElse(rm.bufferType(), "JSON");
        return AsyncMessage.builder()
                .id(id)
                .protocol("casual")
                .destination(destination)
                .correlationId(rm.correlationInformation())
                .replyTo(rm.replyQueue())
                .timestamp(rm.timestamp() != null ? rm.timestamp() : Instant.now())
                .headers(Map.of("X-Casual-Buffer-Type", bufType))
                .payload(Objects.requireNonNullElse(rm.payload(), ""))
                .build();
    }

    private static boolean isLimitReached(List<AsyncMessage> result, int limit) {
        return limit > 0 && result.size() >= limit;
    }

    private List<BrokerConnection> listRemoteCasualConnections() {
        Optional<AsyncBrokerRegistry> registryOpt = brokerRegistrySupplier.get();
        if (registryOpt == null || registryOpt.isEmpty()) {
            return Collections.emptyList();
        }
        List<BrokerConnection> resolved = new ArrayList<>();
        for (BrokerConnection conn : registryOpt.get().listConnections()) {
            if ("casual".equals(conn.protocol().toLowerCase(Locale.ROOT))) {
                resolved.add(conn.resolveWithEnv());
            }
        }
        return resolved;
    }

    private static CasualClient createClient(BrokerConnection conn) {
        String endpoint = conn.endpoint() != null ? conn.endpoint().trim() : "";
        if (endpoint.isEmpty()) {
            return null;
        }
        CasualEndpointUri uri = CasualEndpointUri.parseFlexible(endpoint, CasualClient.DEFAULT_PORT);
        return new CasualClient(uri.host(), uri.port());
    }

    private static UUID parseUuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
