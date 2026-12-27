package com.github.mattiasgreen.wiremock.async.amqp;

import com.github.mattiasgreen.wiremock.async.bridge.MessageBroker;
import com.github.mattiasgreen.wiremock.async.core.BrokerConfigRules;
import com.github.mattiasgreen.wiremock.async.destination.AsyncDestination;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.qpid.protonj2.client.Client;
import org.apache.qpid.protonj2.client.Connection;
import org.apache.qpid.protonj2.client.ConnectionOptions;
import org.apache.qpid.protonj2.client.Delivery;
import org.apache.qpid.protonj2.client.Message;
import org.apache.qpid.protonj2.client.Receiver;
import org.apache.qpid.protonj2.client.ReceiverOptions;
import org.apache.qpid.protonj2.client.Sender;
import org.apache.qpid.protonj2.client.exceptions.ClientException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * AMQP 1.0 MessageBroker implementation supporting both in-memory local queuing
 * and live outbound AMQP 1.0 proxying (e.g. to IBM MQ AMQP channels, ActiveMQ Artemis).
 */
public class AmqpMessageBroker implements MessageBroker, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AmqpMessageBroker.class);

    private final String name;
    private final String brokerUri;
    private final List<String> configuredQueues;
    private final Map<String, Deque<AsyncMessage>> localQueues = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object connectionLock = new Object();

    private volatile Client protonClient;
    private volatile Connection outboundConnection;

    public AmqpMessageBroker(String name) {
        this(name, null, Collections.emptyMap());
    }

    public AmqpMessageBroker(String name, String brokerUri) {
        this(name, brokerUri, Collections.emptyMap());
    }

    public AmqpMessageBroker(String name, String brokerUri, Map<String, String> properties) {
        this.name = Objects.requireNonNullElse(name, "amqp-broker");
        this.brokerUri = brokerUri;
        this.configuredQueues = AmqpMessageMapper.parseConfiguredQueues(properties);
    }

    public String getName() {
        return name;
    }

    public String getBrokerUri() {
        return brokerUri;
    }

    private boolean hasRemoteBroker() {
        return brokerUri != null && !brokerUri.isBlank();
    }

    private Connection getOrCreateConnection() throws ClientException {
        if (closed.get() || !hasRemoteBroker()) {
            return null;
        }
        synchronized (connectionLock) {
            if (closed.get()) {
                return null;
            }
            if (outboundConnection == null) {
                outboundConnection = openOutboundConnection();
            }
            return outboundConnection;
        }
    }

    private Connection openOutboundConnection() throws ClientException {
        try {
            URI uri = URI.create(brokerUri);
            String host = uri.getHost() != null ? uri.getHost() : "127.0.0.1";
            int port = uri.getPort() > 0 ? uri.getPort() : 5672;
            if (protonClient == null) {
                protonClient = Client.create();
            }
            ConnectionOptions options = AmqpMessageMapper.buildConnectionOptions(uri);
            Connection conn = protonClient.connect(host, port, options);
            LOG.info("[AMQP-BROKER] Connected outbound AMQP client to {}:{}", sanitizeForLog(host), port);
            return conn;
        } catch (Exception e) {
            String safeUri = sanitizeBrokerUri(brokerUri);
            String sanitized = sanitizeForLog(e.getMessage());
            LOG.error("[AMQP-BROKER] Failed to connect outbound AMQP client to {}: {}", safeUri, sanitized);
            throw new ClientException("Cannot connect to AMQP broker: " + safeUri, e);
        }
    }

    @Override
    public void send(String channel, AsyncMessage message) {
        if (channel == null || message == null || closed.get()) {
            return;
        }
        if (hasRemoteBroker()) {
            sendRemote(channel, message);
            return;
        }
        localQueues.computeIfAbsent(channel, k -> new ConcurrentLinkedDeque<>()).add(message);
    }

    private void sendRemote(String channel, AsyncMessage message) {
        try {
            Connection conn = getOrCreateConnection();
            if (conn == null) {
                return;
            }
            Message<byte[]> protonMsg = AmqpMessageMapper.buildProtonMessage(channel, message);
            try (Sender sender = conn.openSender(channel)) {
                sender.send(protonMsg);
            }
        } catch (ClientException | RuntimeException e) {
            resetOutboundConnectionQuietly();
            String safeUri = sanitizeBrokerUri(brokerUri);
            String safeChannel = sanitizeForLog(channel);
            String sanitized = sanitizeForLog(e.getMessage());
            LOG.error("[AMQP-BROKER] Live send failed to {} for channel {}: {}", safeUri, safeChannel, sanitized);
            throw new IllegalStateException(
                    "AMQP delivery failed to " + safeUri + " [" + safeChannel + "]: " + sanitized, e);
        }
    }

    private void resetOutboundConnectionQuietly() {
        Connection toClose;
        synchronized (connectionLock) {
            toClose = outboundConnection;
            outboundConnection = null;
        }
        closeQuietly(toClose, "outbound connection");
    }

    @Override
    public AsyncMessage poll(String channel) {
        if (channel == null || closed.get()) {
            return null;
        }
        if (hasRemoteBroker()) {
            AsyncMessage remote = pollRemote(channel);
            if (remote != null) {
                return remote;
            }
        }
        Deque<AsyncMessage> queue = localQueues.get(channel);
        return queue != null ? queue.poll() : null;
    }

    private AsyncMessage pollRemote(String channel) {
        try {
            Connection conn = getOrCreateConnection();
            if (conn == null) {
                return null;
            }
            ReceiverOptions rOpts = new ReceiverOptions();
            rOpts.creditWindow(1);
            try (Receiver receiver = conn.openReceiver(channel, rOpts)) {
                Delivery delivery = receiver.receive(200, TimeUnit.MILLISECONDS);
                if (delivery == null) {
                    return null;
                }
                Message<?> msg = delivery.message();
                delivery.accept();
                return AmqpMessageMapper.toAsyncMessage(channel, msg);
            }
        } catch (Exception e) {
            LOG.debug(
                    "[AMQP-BROKER] Live poll timeout or error on channel {}: {}",
                    sanitizeForLog(channel),
                    sanitizeForLog(e.getMessage()));
            return null;
        }
    }

    @Override
    public int size(String channel) {
        if (channel == null) {
            return 0;
        }
        Deque<AsyncMessage> queue = localQueues.get(channel);
        return queue != null ? queue.size() : 0;
    }

    @Override
    public List<String> listChannels() {
        Set<String> all = new LinkedHashSet<>(localQueues.keySet());
        all.addAll(configuredQueues);
        return Collections.unmodifiableList(new ArrayList<>(all));
    }

    @Override
    public List<AsyncDestination> discoverDestinations() {
        List<AsyncDestination> list = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String q : localQueues.keySet()) {
            seen.add(q);
            list.add(new AsyncDestination("amqp:" + name + ":" + q, "amqp", q, name, size(q), Map.of("type", "QUEUE")));
        }
        for (String q : configuredQueues) {
            if (seen.add(q)) {
                list.add(new AsyncDestination(
                        "amqp:" + name + ":" + q,
                        "amqp",
                        q,
                        name,
                        0,
                        Map.of("type", "QUEUE", "discovery", "CONFIGURED")));
            }
        }
        return Collections.unmodifiableList(list);
    }

    @Override
    public boolean ownsDestination(String destination) {
        return destination != null && (configuredQueues.contains(destination) || localQueues.containsKey(destination));
    }

    @Override
    public List<AsyncMessage> peek(String channel) {
        if (channel == null) {
            return Collections.emptyList();
        }
        Deque<AsyncMessage> queue = localQueues.get(channel);
        return queue != null ? Collections.unmodifiableList(new ArrayList<>(queue)) : Collections.emptyList();
    }

    @Override
    public void purge(String channel) {
        if (channel == null) {
            return;
        }
        Deque<AsyncMessage> queue = localQueues.get(channel);
        if (queue != null) {
            queue.clear();
        }
    }

    @Override
    public void close() {
        closed.set(true);
        localQueues.clear();
        Connection connToClose;
        Client clientToClose;
        synchronized (connectionLock) {
            connToClose = outboundConnection;
            outboundConnection = null;
            clientToClose = protonClient;
            protonClient = null;
        }
        closeQuietly(connToClose, "outbound connection");
        closeQuietly(clientToClose, "client");
    }

    private static void closeQuietly(AutoCloseable closeable, String label) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            LOG.debug("[AMQP-BROKER] Error closing {}: {}", sanitizeForLog(label), sanitizeForLog(e.getMessage()));
        }
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }

    private static String sanitizeBrokerUri(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            return "";
        }
        return sanitizeForLog(BrokerConfigRules.maskEndpointUri(rawUri));
    }
}
