package com.github.mattiasgreen.wiremock.async.engine;

import com.github.mattiasgreen.wiremock.async.connection.AsyncBrokerRegistry;
import com.github.mattiasgreen.wiremock.async.connection.BrokerConnection;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.destination.BrokerRegistryDestinationAdapter;
import com.github.mattiasgreen.wiremock.async.destination.DestinationProvider;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Package-private coordinator managing destination providers, broker-registry adapters,
 * and custom destination publishers for {@link AsyncEngine}.
 */
final class AsyncDestinationCoordinator {

    private static final Logger LOG = LoggerFactory.getLogger(AsyncDestinationCoordinator.class);
    private static final List<String> BUILT_IN_PROTOCOLS = List.of("in-memory", "kafka", "amqp", "ibmmq");

    private final List<DestinationProvider> builtInAdapters;
    private final Supplier<AsyncBrokerRegistry> registrySupplier;
    private final Map<String, DestinationProvider> registryAdapters = new ConcurrentHashMap<>();
    private final List<DestinationProvider> destinationProviders = new CopyOnWriteArrayList<>();
    private final Map<String, BiConsumer<String, AsyncMessage>> destinationPublishers = new ConcurrentHashMap<>();

    private volatile Supplier<Collection<DestinationProvider>> extensionProvidersSupplier;

    AsyncDestinationCoordinator(
            List<DestinationProvider> builtInAdapters, Supplier<AsyncBrokerRegistry> registrySupplier) {
        this.builtInAdapters = List.copyOf(builtInAdapters);
        this.registrySupplier = Objects.requireNonNull(registrySupplier, "registrySupplier must not be null");
    }

    void setExtensionProvidersSupplier(Supplier<Collection<DestinationProvider>> supplier) {
        this.extensionProvidersSupplier = supplier;
    }

    void registerDestinationProvider(DestinationProvider provider) {
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(provider.getProtocol(), "provider protocol must not be null");
        if (!destinationProviders.contains(provider)) {
            destinationProviders.add(provider);
        }
        String proto = sanitizeForLog(provider.getProtocol().toLowerCase(Locale.ROOT));
        LOG.info("[ASYNC-ENGINE] Registered destination provider for protocol [{}]", proto);
    }

    void registerPublisher(String destination, BiConsumer<String, AsyncMessage> publisher) {
        if (destination != null && publisher != null) {
            destinationPublishers.put(destination, publisher);
        }
    }

    void clearPublishers() {
        destinationPublishers.clear();
    }

    Optional<DestinationProvider> getDestinationProvider(String protocol) {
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

    List<AsyncDestination> listAllDestinations() {
        List<AsyncDestination> result = new ArrayList<>();
        for (String proto : allKnownProtocols()) {
            collectDestinationsForProtocol(result, proto);
        }
        return Collections.unmodifiableList(result);
    }

    List<AsyncMessage> peekMessages(String protocol, String destination, int limit) {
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

    boolean deleteMessage(String protocol, String destination, String messageId) {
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

    void purgeDestination(String protocol, String destination) {
        if (isBlank(protocol) || isBlank(destination)) {
            return;
        }
        String proto = protocol.toLowerCase(Locale.ROOT);
        for (DestinationProvider adapter : resolveAdapters(proto)) {
            adapter.purgeDestination(destination);
        }
    }

    boolean dispatchToAdaptersAndPublishers(String proto, String destination, AsyncMessage canonical) {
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

    boolean deliverViaAdapters(String proto, String destination, AsyncMessage reply) {
        for (DestinationProvider adapter : resolveAdapters(proto)) {
            if (adapter.publishMessage(destination, reply)) {
                return true;
            }
        }
        return false;
    }

    private List<DestinationProvider> resolveAdapters(String protocol) {
        String proto = protocol.toLowerCase(Locale.ROOT);
        List<DestinationProvider> adapters = new ArrayList<>();
        addMatchingAdapters(adapters, builtInAdapters, proto);
        adapters.add(registryAdapters.computeIfAbsent(
                proto, p -> new BrokerRegistryDestinationAdapter(p, registrySupplier)));
        addMatchingAdapters(adapters, discoveredExtensionProviders(), proto);
        addMatchingAdapters(adapters, destinationProviders, proto);
        return adapters;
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

    private Set<String> allKnownProtocols() {
        Set<String> protocols = new LinkedHashSet<>(BUILT_IN_PROTOCOLS);
        addRegistryProtocols(protocols);
        addProviderProtocols(protocols, discoveredExtensionProviders());
        addProviderProtocols(protocols, destinationProviders);
        return protocols;
    }

    private void addRegistryProtocols(Set<String> protocols) {
        AsyncBrokerRegistry registry = registrySupplier.get();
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

    private static void addMatchingAdapters(
            List<DestinationProvider> target, Collection<DestinationProvider> source, String proto) {
        for (DestinationProvider candidate : source) {
            if (proto.equals(candidate.getProtocol().toLowerCase(Locale.ROOT)) && !target.contains(candidate)) {
                target.add(candidate);
            }
        }
    }

    private void collectDestinationsForProtocol(List<AsyncDestination> result, String protocol) {
        for (DestinationProvider adapter : resolveAdapters(protocol)) {
            List<AsyncDestination> discovered = adapter.listDestinations();
            if (discovered != null && !discovered.isEmpty()) {
                result.addAll(discovered);
            }
        }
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

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }

    static AsyncMessage normalizeMessage(String protocol, String destination, AsyncMessage msg) {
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
}
