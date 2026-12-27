package com.github.mattiasgreen.wiremock.casual;

import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import javax.transaction.xa.Xid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.buffer.type.JsonBuffer;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.AtmiFlags;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.Flag;
import se.laz.casual.api.flags.TransactionState;
import se.laz.casual.api.flags.XAFlags;
import se.laz.casual.api.network.protocol.messages.CasualNWMessage;
import se.laz.casual.api.network.protocol.messages.CasualNWMessageType;
import se.laz.casual.api.network.protocol.messages.CasualNetworkTransmittable;
import se.laz.casual.api.queue.QueueMessage;
import se.laz.casual.api.xa.XID;
import se.laz.casual.internal.network.NetworkConnection;
import se.laz.casual.jca.SpanId;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.outbound.NettyConnectionInformation;
import se.laz.casual.network.outbound.NettyNetworkConnection;
import se.laz.casual.network.protocol.messages.CasualNWMessageImpl;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryRequestMessage;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.EnqueueMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;

/**
 * High-level Casual client backed by {@link NettyNetworkConnection}.
 * Supports domain connect handshake, discovery, service calls (tpcall), and 2PC/XA transaction messages.
 *
 * <p>Terminal CLI and console execution concerns are encapsulated in {@link CasualCli}.
 */
public class CasualClient implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CasualClient.class);

    static {
        CasualProtocolConfig.ensureInitialized();
    }

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 7772;
    public static final int DEFAULT_TIMEOUT_SECONDS = 4;
    public static final String TIMEOUT_PROPERTY = "wiremock.casual.upstream.timeout.seconds";

    /**
     * Sealed connection lifecycle state for {@link CasualClient}, replacing scattered nullable fields.
     */
    public sealed interface ClientConnectionState
            permits ClientConnectionState.Disconnected, ClientConnectionState.Connected {

        record Disconnected() implements ClientConnectionState {}

        record Connected(NetworkConnection connection, ProtocolVersion protocolVersion, UUID remoteDomainId)
                implements ClientConnectionState {
            public Connected {
                Objects.requireNonNull(connection, "connection must not be null");
                protocolVersion = protocolVersion != null ? protocolVersion : ProtocolVersion.VERSION_1_0;
            }

            public boolean isActive() {
                return connection.isActive();
            }
        }
    }

    private final String host;
    private final int port;
    private final UUID domainId;
    private final String domainName;
    private final int timeoutSeconds;

    private final AtomicReference<ClientConnectionState> connectionState =
            new AtomicReference<>(new ClientConnectionState.Disconnected());

    public ClientConnectionState getConnectionState() {
        return connectionState.get();
    }

    public synchronized NetworkConnection getActiveConnection() {
        connect();
        if (connectionState.get() instanceof ClientConnectionState.Connected connected) {
            return connected.connection();
        }
        throw new IllegalStateException("CasualClient is not connected to " + host + ":" + port);
    }

    public CasualClient(String host, int port) {
        this(host, port, resolveDefaultTimeout());
    }

    public CasualClient(String host, int port, int timeoutSeconds) {
        this(host, port, UUID.randomUUID(), "casual-client", timeoutSeconds);
    }

    public CasualClient(String host, int port, UUID domainId, String domainName) {
        this(host, port, domainId, domainName, resolveDefaultTimeout());
    }

    public CasualClient(String host, int port, UUID domainId, String domainName, int timeoutSeconds) {
        this.host = Objects.requireNonNull(host, "host must not be null");
        this.port = port;
        this.domainId = Objects.requireNonNull(domainId, "domainId must not be null");
        this.domainName = Objects.requireNonNull(domainName, "domainName must not be null");
        this.timeoutSeconds = timeoutSeconds > 0 ? timeoutSeconds : resolveDefaultTimeout();
    }

    public static CasualClient create(String host, int port) {
        return new CasualClient(host, port);
    }

    public static CasualClient create(String host, int port, int timeoutSeconds) {
        return new CasualClient(host, port, timeoutSeconds);
    }

    public static int resolveDefaultTimeout() {
        return Integer.getInteger(TIMEOUT_PROPERTY, DEFAULT_TIMEOUT_SECONDS);
    }

    public synchronized CasualClient connect() {
        ClientConnectionState current = connectionState.get();
        if (current instanceof ClientConnectionState.Connected connected) {
            if (connected.isActive()) {
                return this;
            }
            closeQuietly(connected.connection());
            connectionState.set(new ClientConnectionState.Disconnected());
        }
        String safeHost = sanitizeLog(host);
        LOG.debug("[CASUAL-CLIENT] Connecting to Casual domain at {}:{}", safeHost, port);

        NettyConnectionInformation ci = NettyConnectionInformation.createBuilder()
                .withAddress(new InetSocketAddress(host, port))
                .withDomainId(domainId)
                .withDomainName(domainName)
                .build();

        NetworkConnection connection = NettyNetworkConnection.of(
                ci,
                reason -> LOG.warn(
                        "[CASUAL-CLIENT] Connection lost to {}:{}: {}",
                        safeHost,
                        port,
                        sanitizeLog(reason != null ? reason.getMessage() : null)));
        ProtocolVersion negotiated =
                Objects.requireNonNullElse(connection.getProtocolVersion(), ProtocolVersion.VERSION_1_0);
        UUID remoteId =
                connection.getDomainId() != null ? connection.getDomainId().getId() : null;
        connectionState.set(new ClientConnectionState.Connected(connection, negotiated, remoteId));
        LOG.info(
                "[CASUAL-CLIENT] Connected to Casual domain at {}:{} (negotiated protocol version: {})",
                safeHost,
                port,
                negotiated);
        return this;
    }

    public boolean isConnected() {
        return connectionState.get() instanceof ClientConnectionState.Connected connected && connected.isActive();
    }

    public ProtocolVersion getProtocolVersion() {
        return connectionState.get() instanceof ClientConnectionState.Connected connected
                ? connected.protocolVersion()
                : ProtocolVersion.VERSION_1_0;
    }

    public UUID getRemoteDomainId() {
        return connectionState.get() instanceof ClientConnectionState.Connected connected
                ? connected.remoteDomainId()
                : null;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public CasualCallResult call(String serviceName, String jsonPayload) throws Exception {
        return call(serviceName, "JSON", jsonPayload);
    }

    public CasualCallResult call(String serviceName, String bufferType, String payload) throws Exception {
        return call(serviceName, bufferType, payload, java.nio.charset.StandardCharsets.UTF_8);
    }

    public CasualCallResult call(
            String serviceName, String bufferType, String payload, java.nio.charset.Charset charset) throws Exception {
        Objects.requireNonNull(serviceName, "serviceName must not be null");
        connect();

        java.nio.charset.Charset effectiveCharset =
                Objects.requireNonNullElse(charset, java.nio.charset.StandardCharsets.UTF_8);
        ServiceBuffer buffer = CasualBufferUtils.wrapPayload(bufferType, payload, effectiveCharset);
        long startNanos = System.nanoTime();
        CasualServiceCallReplyMessage reply = tpcall(serviceName, buffer);
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        String replyType = resolveReplyBufferType(reply, bufferType, "JSON");
        String replyPayload = CasualBufferUtils.extractPayload(reply.getServiceBuffer(), effectiveCharset);

        return new CasualCallResult(
                serviceName,
                reply.getError(),
                reply.getUserDefinedCode(),
                reply.getExecution(),
                replyType,
                replyPayload,
                durationMs);
    }

    public CasualCallResult call(String serviceName, byte[] binaryPayload) throws Exception {
        return call(serviceName, "X_OCTET", binaryPayload);
    }

    public CasualCallResult call(String serviceName, String bufferType, byte[] binaryPayload) throws Exception {
        Objects.requireNonNull(serviceName, "serviceName must not be null");
        connect();

        ServiceBuffer buffer = CasualBufferUtils.wrapPayload(bufferType, binaryPayload);
        long startNanos = System.nanoTime();
        CasualServiceCallReplyMessage reply = tpcall(serviceName, buffer);
        long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        String replyType = resolveReplyBufferType(reply, bufferType, "X_OCTET");
        String replyPayload = CasualBufferUtils.extractPayload(reply.getServiceBuffer());

        return new CasualCallResult(
                serviceName,
                reply.getError(),
                reply.getUserDefinedCode(),
                reply.getExecution(),
                replyType,
                replyPayload,
                durationMs);
    }

    private static String resolveReplyBufferType(
            CasualServiceCallReplyMessage reply, String fallbackType, String defaultType) {
        if (reply.getServiceBuffer() != null) {
            return reply.getServiceBuffer().getType();
        }
        return Objects.requireNonNullElse(fallbackType, defaultType);
    }

    public CasualServiceCallReplyMessage tpcall(String serviceName, String jsonPayload) throws Exception {
        return tpcall(serviceName, jsonPayload, XID.NULL_XID);
    }

    public CasualServiceCallReplyMessage tpcall(String serviceName, String jsonPayload, Xid xid) throws Exception {
        ServiceBuffer buffer = ServiceBuffer.of(JsonBuffer.of(jsonPayload));
        return tpcall(serviceName, buffer, xid);
    }

    public CasualServiceCallReplyMessage tpcall(String serviceName, ServiceBuffer buffer) throws Exception {
        return tpcall(serviceName, buffer, XID.NULL_XID);
    }

    public CasualServiceCallReplyMessage tpcall(String serviceName, ServiceBuffer buffer, Xid xid) throws Exception {
        connect();
        ProtocolVersion version = Objects.requireNonNullElse(getProtocolVersion(), ProtocolVersion.VERSION_1_0);
        CasualServiceCallRequestMessage.Builder b = CasualServiceCallRequestMessage.createBuilder()
                .setProtocolVersion(version)
                .setExecution(UUID.randomUUID())
                .setServiceName(serviceName)
                .setTimeout((long) timeoutSeconds * 1000)
                .setParentName(domainName)
                .setXid(Objects.requireNonNullElse(xid, XID.NULL_XID))
                .setXatmiFlags(Flag.of(AtmiFlags.NOFLAG))
                .setServiceBuffer(buffer);

        if (version.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_3)) {
            b.setParentSpan(SpanId.of());
        }

        return forwardServiceCall(b.build());
    }

    /**
     * Forwards an existing {@link CasualServiceCallRequestMessage} over TCP, automatically
     * adapting protocol version and SpanId fields to the upstream domain's negotiated version.
     */
    public CasualServiceCallReplyMessage forwardServiceCall(CasualServiceCallRequestMessage req) throws Exception {
        connect();
        ProtocolVersion version = getProtocolVersion();
        Flag<AtmiFlags> requestFlags = CasualProtocolConfig.safeXatmiFlags(req);
        CasualServiceCallRequestMessage adapted = adaptServiceCallRequest(req, version, requestFlags);

        CasualNWMessage<CasualServiceCallRequestMessage> nwMsg = CasualNWMessageImpl.of(UUID.randomUUID(), adapted);
        if (requestFlags.isSet(AtmiFlags.TPNOREPLY)) {
            getActiveConnection().requestNoReply(nwMsg);
            return buildNoReplyAck(req, version);
        }
        CompletableFuture<CasualNWMessage<CasualServiceCallReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(
                future,
                timeoutSeconds,
                TimeUnit.SECONDS,
                "Upstream Casual call [" + sanitizeLog(req.getServiceName()) + "]");
    }

    private CasualServiceCallRequestMessage adaptServiceCallRequest(
            CasualServiceCallRequestMessage req, ProtocolVersion version, Flag<AtmiFlags> requestFlags) {
        CasualServiceCallRequestMessage.Builder b = CasualServiceCallRequestMessage.createBuilder()
                .setProtocolVersion(version)
                .setExecution(Objects.requireNonNullElseGet(req.getExecution(), UUID::randomUUID))
                .setServiceName(req.getServiceName())
                .setTimeout(req.getTimeout())
                .setParentName(req.getParentName())
                .setXid(req.getXid())
                .setXatmiFlags(requestFlags)
                .setServiceBuffer(req.getServiceBuffer());
        if (version.isGreaterThanOrEqualTo(ProtocolVersion.VERSION_1_3)) {
            SpanId span = req.getType() != CasualNWMessageType.SERVICE_CALL_REQUEST ? req.getParentSpan() : null;
            b.setParentSpan(Objects.requireNonNullElseGet(span, SpanId::of));
        }
        return b.build();
    }

    private CasualServiceCallReplyMessage buildNoReplyAck(
            CasualServiceCallRequestMessage req, ProtocolVersion version) {
        CasualServiceCallReplyMessage.Builder replyBuilder = CasualServiceCallReplyMessage.createBuilder()
                .setProtocolVersion(version)
                .setExecution(Objects.requireNonNullElseGet(req.getExecution(), UUID::randomUUID))
                .setError(ErrorState.OK)
                .setUserSuppliedError(0)
                .setTransactionState(TransactionState.TX_ACTIVE)
                .setServiceBuffer(ServiceBuffer.empty());
        if (version.isLessThan(ProtocolVersion.VERSION_1_3)) {
            replyBuilder.setXid(Objects.requireNonNullElse(req.getXid(), XID.NULL_XID));
        }
        return replyBuilder.build();
    }

    public CasualDomainDiscoveryReplyMessage discover(String... serviceNames) throws Exception {
        return discover(serviceNames != null ? Arrays.asList(serviceNames) : Collections.emptyList());
    }

    public CasualDomainDiscoveryReplyMessage discover(List<String> serviceNames) throws Exception {
        return discoverServices(serviceNames, timeoutSeconds, TimeUnit.SECONDS);
    }

    public CasualDomainDiscoveryReplyMessage discover(UUID execution, List<String> serviceNames) throws Exception {
        return discoverServices(execution, serviceNames, timeoutSeconds, TimeUnit.SECONDS);
    }

    public CasualDomainDiscoveryReplyMessage discoverServices(List<String> serviceNames) throws Exception {
        return discoverServices(serviceNames, timeoutSeconds, TimeUnit.SECONDS);
    }

    public CasualDomainDiscoveryReplyMessage discoverServices(List<String> serviceNames, long timeout, TimeUnit unit)
            throws Exception {
        return discoverServices(UUID.randomUUID(), serviceNames, timeout, unit);
    }

    public CasualDomainDiscoveryReplyMessage discoverServices(
            UUID execution, List<String> serviceNames, long timeout, TimeUnit unit) throws Exception {
        CasualDomainDiscoveryRequestMessage.CasualDomainDiscoveryRequestMessageBuilder builder =
                CasualDomainDiscoveryRequestMessage.createBuilder();
        builder.setExecution(Objects.requireNonNullElseGet(execution, UUID::randomUUID));
        builder.setDomainId(domainId);
        builder.setDomainName(domainName);
        builder.setServiceNames(Objects.requireNonNullElse(serviceNames, Collections.emptyList()));
        builder.setQueueNames(Collections.emptyList());

        CasualNWMessage<CasualDomainDiscoveryRequestMessage> nwMsg =
                CasualNWMessageImpl.of(UUID.randomUUID(), builder.build());
        CompletableFuture<CasualNWMessage<CasualDomainDiscoveryReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(future, timeout, unit, "Casual domain discovery");
    }

    public CasualTransactionResourcePrepareReplyMessage prepare(Xid xid, int resourceId) throws Exception {
        return prepare(xid, resourceId, Flag.of(XAFlags.TMNOFLAGS));
    }

    public CasualTransactionResourcePrepareReplyMessage prepare(Xid xid, int resourceId, Flag<XAFlags> flags)
            throws Exception {
        CasualTransactionResourcePrepareRequestMessage req =
                CasualTransactionResourcePrepareRequestMessage.of(UUID.randomUUID(), xid, resourceId, flags);
        CasualNWMessage<CasualTransactionResourcePrepareRequestMessage> nwMsg =
                CasualNWMessageImpl.of(UUID.randomUUID(), req);
        CompletableFuture<CasualNWMessage<CasualTransactionResourcePrepareReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(future, timeoutSeconds, TimeUnit.SECONDS, "Casual XA prepare");
    }

    public CasualTransactionResourceCommitReplyMessage commit(Xid xid, int resourceId, boolean onePhase)
            throws Exception {
        Flag<XAFlags> flags = Flag.of(onePhase ? XAFlags.TMONEPHASE : XAFlags.TMNOFLAGS);
        return commit(xid, resourceId, flags);
    }

    public CasualTransactionResourceCommitReplyMessage commit(Xid xid, int resourceId, Flag<XAFlags> flags)
            throws Exception {
        CasualTransactionResourceCommitRequestMessage req =
                CasualTransactionResourceCommitRequestMessage.of(UUID.randomUUID(), xid, resourceId, flags);
        CasualNWMessage<CasualTransactionResourceCommitRequestMessage> nwMsg =
                CasualNWMessageImpl.of(UUID.randomUUID(), req);
        CompletableFuture<CasualNWMessage<CasualTransactionResourceCommitReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(future, timeoutSeconds, TimeUnit.SECONDS, "Casual XA commit");
    }

    public CasualTransactionResourceRollbackReplyMessage rollback(Xid xid, int resourceId) throws Exception {
        return rollback(xid, resourceId, Flag.of(XAFlags.TMNOFLAGS));
    }

    public CasualTransactionResourceRollbackReplyMessage rollback(Xid xid, int resourceId, Flag<XAFlags> flags)
            throws Exception {
        CasualTransactionResourceRollbackRequestMessage req =
                CasualTransactionResourceRollbackRequestMessage.of(UUID.randomUUID(), xid, resourceId, flags);
        CasualNWMessage<CasualTransactionResourceRollbackRequestMessage> nwMsg =
                CasualNWMessageImpl.of(UUID.randomUUID(), req);
        CompletableFuture<CasualNWMessage<CasualTransactionResourceRollbackReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(future, timeoutSeconds, TimeUnit.SECONDS, "Casual XA rollback");
    }

    public CasualEnqueueReplyMessage enqueue(String queueName, String jsonPayload) throws Exception {
        return enqueue(queueName, jsonPayload, XID.NULL_XID);
    }

    public CasualEnqueueReplyMessage enqueue(String queueName, String jsonPayload, Xid xid) throws Exception {
        connect();
        ServiceBuffer buffer = ServiceBuffer.of(JsonBuffer.of(jsonPayload));
        QueueMessage qm = QueueMessage.createBuilder()
                .withId(UUID.randomUUID())
                .withPayload(buffer)
                .build();
        EnqueueMessage em = EnqueueMessage.of(qm);

        CasualEnqueueRequestMessage req = CasualEnqueueRequestMessage.createBuilder()
                .withExecution(UUID.randomUUID())
                .withQueueName(queueName)
                .withXid(Objects.requireNonNullElse(xid, XID.NULL_XID))
                .withMessage(em)
                .build();

        CasualNWMessage<CasualEnqueueRequestMessage> nwMsg = CasualNWMessageImpl.of(UUID.randomUUID(), req);
        CompletableFuture<CasualNWMessage<CasualEnqueueReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(future, timeoutSeconds, TimeUnit.SECONDS, "Casual queue enqueue");
    }

    public CasualDequeueReplyMessage dequeue(String queueName) throws Exception {
        return dequeue(queueName, XID.NULL_XID);
    }

    public CasualDequeueReplyMessage dequeue(String queueName, Xid xid) throws Exception {
        connect();
        CasualDequeueRequestMessage req = CasualDequeueRequestMessage.createBuilder()
                .withExecution(UUID.randomUUID())
                .withQueueName(queueName)
                .withXid(Objects.requireNonNullElse(xid, XID.NULL_XID))
                .withSelectorProperties("")
                .withSelectorUUID(new UUID(0, 0))
                .withBlock(false)
                .build();

        CasualNWMessage<CasualDequeueRequestMessage> nwMsg = CasualNWMessageImpl.of(UUID.randomUUID(), req);
        CompletableFuture<CasualNWMessage<CasualDequeueReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(future, timeoutSeconds, TimeUnit.SECONDS, "Casual queue dequeue");
    }

    public CasualDomainDiscoveryReplyMessage discoverQueues(List<String> queueNames) throws Exception {
        CasualDomainDiscoveryRequestMessage.CasualDomainDiscoveryRequestMessageBuilder builder =
                CasualDomainDiscoveryRequestMessage.createBuilder();
        builder.setExecution(UUID.randomUUID());
        builder.setDomainId(domainId);
        builder.setDomainName(domainName);
        builder.setServiceNames(Collections.emptyList());
        builder.setQueueNames(Objects.requireNonNullElse(queueNames, Collections.emptyList()));

        CasualNWMessage<CasualDomainDiscoveryRequestMessage> nwMsg =
                CasualNWMessageImpl.of(UUID.randomUUID(), builder.build());
        CompletableFuture<CasualNWMessage<CasualDomainDiscoveryReplyMessage>> future =
                getActiveConnection().request(nwMsg);
        return awaitReply(future, timeoutSeconds, TimeUnit.SECONDS, "Casual queue discovery");
    }

    private <T extends CasualNetworkTransmittable> T awaitReply(
            CompletableFuture<CasualNWMessage<T>> future, long timeout, TimeUnit unit, String operation)
            throws Exception {
        try {
            return future.get(timeout, unit).getMessage();
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new TimeoutException(String.format(
                    "%s to [%s:%d] timed out after %d %s", operation, sanitizeLog(host), port, timeout, unit));
        }
    }

    public boolean ping() {
        try {
            connect();
            return isConnected();
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public synchronized void close() {
        ClientConnectionState previous = connectionState.getAndSet(new ClientConnectionState.Disconnected());
        if (previous instanceof ClientConnectionState.Connected connected) {
            closeQuietly(connected.connection());
        }
    }

    private static void closeQuietly(NetworkConnection connection) {
        try {
            connection.close();
        } catch (Exception e) {
            LOG.trace("Exception while closing network connection", e);
        }
    }

    private static String sanitizeLog(String value) {
        return value != null ? value.replaceAll("[\r\n]", "") : "";
    }

    // =========================================================================
    // CLI Entry Point & Runner (delegates to CasualCli)
    // =========================================================================

    public static void main(String[] args) {
        CasualCli.main(args);
    }

    public static int run(String[] args, PrintStream out, PrintStream err) {
        return CasualCli.run(args, System.in, out, err);
    }

    public static int run(String[] args, PrintStream out, PrintStream err, InputStream in) {
        return CasualCli.run(args, in, out, err);
    }
}
