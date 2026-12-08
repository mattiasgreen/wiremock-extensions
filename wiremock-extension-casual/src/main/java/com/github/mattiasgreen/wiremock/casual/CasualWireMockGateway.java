package com.github.mattiasgreen.wiremock.casual;

import com.github.mattiasgreen.wiremock.casual.core.CasualEndpointUri;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.extension.WireMockServices;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.flags.AtmiFlags;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryRequestMessage;
import se.laz.casual.network.protocol.messages.domain.Service;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualDequeueRequestMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueReplyMessage;
import se.laz.casual.network.protocol.messages.queue.CasualEnqueueRequestMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;

/**
 * In-process Casual Domain Gateway server for WireMock.
 * Listens on a TCP port and bridges Casual XATMI protocol messages
 * to WireMock stub definitions using {@link CasualHttpMediation}, {@link CasualStorePort},
 * and {@link CasualTransactionCoordinator}.
 */
public class CasualWireMockGateway
        implements AutoCloseable,
                CasualServer.ServiceHandler,
                CasualServer.TransactionHandler,
                CasualServer.QueueHandler {

    private static final Logger LOG = LoggerFactory.getLogger(CasualWireMockGateway.class);

    static {
        CasualProtocolConfig.ensureInitialized();
    }

    private final int port;
    private final CasualStorePort storePort;
    private final int workerThreads;
    private final UUID domainId;
    private final String domainName;

    private final CasualUpstreamClientPool upstreamClientPool;
    private final CasualServiceDiscovery serviceDiscovery;
    private final Set<String> inFlightProxyCalls = ConcurrentHashMap.newKeySet();
    private final CasualTransactionCoordinator transactionCoordinator = new CasualTransactionCoordinator();
    private final CasualQueueStore queueStore = new CasualQueueStore();

    private CasualServer server;

    public CasualWireMockGateway(int port, CasualStorePort storePort) {
        this(port, storePort, resolveDefaultTimeout());
    }

    public CasualWireMockGateway(int port, String wireMockBaseUrl) {
        this(port, resolveDefaultStorePort(null, wireMockBaseUrl), resolveDefaultTimeout());
    }

    public CasualWireMockGateway(int port, WireMockServer wireMockServer) {
        this(port, resolveDefaultStorePort(wireMockServer, null), resolveDefaultTimeout());
    }

    public CasualWireMockGateway(
            int port, String wireMockBaseUrl, WireMockServer wireMockServer, int upstreamTimeoutSeconds) {
        this(port, resolveDefaultStorePort(wireMockServer, wireMockBaseUrl), upstreamTimeoutSeconds);
    }

    public CasualWireMockGateway(int port, CasualStorePort storePort, int upstreamTimeoutSeconds) {
        this(port, storePort, upstreamTimeoutSeconds, 0);
    }

    public CasualWireMockGateway(int port, CasualStorePort storePort, int upstreamTimeoutSeconds, int workerThreads) {
        this.port = port;
        this.storePort = storePort != null ? storePort : resolveDefaultStorePort(null, "http://localhost:8080");
        int effectiveTimeout = upstreamTimeoutSeconds > 0 ? upstreamTimeoutSeconds : resolveDefaultTimeout();
        this.workerThreads = Math.max(0, workerThreads);
        this.domainId = UUID.randomUUID();
        this.domainName = "wiremock-casual-domain";
        this.upstreamClientPool = new CasualUpstreamClientPool(domainId, domainName, effectiveTimeout);
        this.serviceDiscovery = new CasualServiceDiscovery(this.storePort, this.upstreamClientPool);
    }

    static CasualStorePort resolveDefaultStorePort(WireMockServer wireMockServer, String wireMockBaseUrl) {
        if (wireMockServer != null) {
            return new WireMockStoreAdapter(wireMockServer, null, wireMockBaseUrl);
        }
        if (wireMockBaseUrl != null && !wireMockBaseUrl.isBlank()) {
            return new HttpCasualStoreAdapter(wireMockBaseUrl);
        }
        Optional<WireMockServices> registryServices =
                CasualRegistry.getInstance().getWireMockServices();
        if (registryServices.isPresent()) {
            return new WireMockStoreAdapter(registryServices.get(), "http://localhost:8080");
        }
        return new HttpCasualStoreAdapter("http://localhost:8080");
    }

    private static int resolveDefaultTimeout() {
        return Integer.getInteger(CasualClient.TIMEOUT_PROPERTY, CasualClient.DEFAULT_TIMEOUT_SECONDS);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private int port = 0;
        private String wireMockBaseUrl;
        private WireMockServer wireMockServer;
        private CasualStorePort storePort;
        private int upstreamTimeoutSeconds = 0;
        private int workerThreads = 0;

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder wireMockBaseUrl(String wireMockBaseUrl) {
            this.wireMockBaseUrl = wireMockBaseUrl;
            return this;
        }

        public Builder wireMockServer(WireMockServer wireMockServer) {
            this.wireMockServer = wireMockServer;
            if (wireMockServer != null
                    && wireMockServer.isRunning()
                    && (this.wireMockBaseUrl == null || this.wireMockBaseUrl.isBlank())) {
                this.wireMockBaseUrl = wireMockServer.baseUrl();
            }
            return this;
        }

        public Builder storePort(CasualStorePort storePort) {
            this.storePort = storePort;
            return this;
        }

        public Builder upstreamTimeoutSeconds(int seconds) {
            this.upstreamTimeoutSeconds = seconds;
            return this;
        }

        public Builder workerThreads(int workerThreads) {
            this.workerThreads = Math.max(0, workerThreads);
            return this;
        }

        public CasualWireMockGateway build() {
            CasualStorePort resolvedStore = storePort;
            if (resolvedStore == null) {
                resolvedStore = resolveDefaultStorePort(wireMockServer, wireMockBaseUrl);
            }
            return new CasualWireMockGateway(port, resolvedStore, upstreamTimeoutSeconds, workerThreads);
        }
    }

    public synchronized void start() throws InterruptedException {
        if (server != null && server.isRunning()) {
            throw new IllegalStateException("CasualWireMockGateway is already running on port " + server.getPort());
        }
        CasualServer newServer = buildCasualServer();
        newServer.start();
        server = newServer;
        LOG.info("CasualWireMockGateway listening on TCP port {}", newServer.getPort());
    }

    private CasualServer buildCasualServer() {
        return CasualServer.builder()
                .port(port)
                .domainId(domainId)
                .domainName(domainName)
                .discoveryHandler(new CasualServer.DiscoveryHandler() {
                    @Override
                    public List<Service> discover(List<String> serviceNames) {
                        return serviceDiscovery.discover(serviceNames);
                    }

                    @Override
                    public List<Service> discover(CasualDomainDiscoveryRequestMessage request) {
                        return serviceDiscovery.discover(request);
                    }
                })
                .serviceHandler(this)
                .transactionHandler(this)
                .queueHandler(this)
                .queueDiscoveryHandler(queueStore::getDiscoveredQueues)
                .workerThreads(workerThreads)
                .build();
    }

    public synchronized int getPort() {
        if (server == null) {
            throw new IllegalStateException("Gateway has not been started");
        }
        return server.getPort();
    }

    public synchronized boolean isRunning() {
        return server != null && server.isRunning();
    }

    public CasualTransactionCoordinator getTransactionCoordinator() {
        return transactionCoordinator;
    }

    public CasualQueueStore getQueueStore() {
        return queueStore;
    }

    public CasualStorePort getStorePort() {
        return storePort;
    }

    @Override
    public synchronized void close() {
        if (server != null) {
            server.close();
            server = null;
        }
        upstreamClientPool.close();
        LOG.info("CasualWireMockGateway stopped");
    }

    @Override
    public CasualServiceCallReplyMessage handle(CasualServiceCallRequestMessage req) {
        return handleServiceCall(req, null);
    }

    @Override
    public CasualServiceCallReplyMessage handle(CasualServiceCallRequestMessage req, SocketAddress remoteAddress) {
        return handleServiceCall(req, remoteAddress);
    }

    public CasualServiceCallReplyMessage handleServiceCall(CasualServiceCallRequestMessage req) {
        return handleServiceCall(req, null);
    }

    public CasualServiceCallReplyMessage handleServiceCall(
            CasualServiceCallRequestMessage req, SocketAddress remoteAddress) {
        String clientIp = extractClientIp(remoteAddress);
        ImmutableRequest wiremockRequest = CasualHttpMediation.buildProbeRequest(storePort.getBaseUrl(), req, clientIp);
        Optional<StubMapping> matchedStubOpt = storePort.findMatchingStub(wiremockRequest);
        if (matchedStubOpt.isPresent()) {
            return handleMatchedStub(req, matchedStubOpt.get(), wiremockRequest);
        }
        return handleUnmatchedService(req, wiremockRequest);
    }

    private CasualServiceCallReplyMessage handleMatchedStub(
            CasualServiceCallRequestMessage req, StubMapping stub, ImmutableRequest wiremockRequest) {
        String serviceName = req.getServiceName();
        if (CasualServiceDiscovery.isCasualTargetStub(stub)) {
            String targetUrl = CasualServiceDiscovery.extractCasualTargetUrl(stub);
            logProxyMatch(req, stub, serviceName, targetUrl);
            return executePureCasualProxy(req, stub, wiremockRequest, targetUrl);
        }
        LOG.debug(
                "[CASUAL-GATEWAY-MOCK] Service [{}] matched offline mock stub [{}]",
                sanitizeLog(serviceName),
                stub.getId());
        CasualHttpMediation.ExecutionResult result =
                CasualHttpMediation.translateOfflineStub(req, stub, wiremockRequest, storePort);
        if (!isNoReply(req) && !isNoTran(req)) {
            transactionCoordinator.recordLocalCall(
                    req.getXid(), result.prepareVote(), result.commitVote(), result.rollbackVote());
        }
        storePort.recordServeEvent(result.serveEvent());
        return result.reply();
    }

    private void logProxyMatch(
            CasualServiceCallRequestMessage req, StubMapping stub, String serviceName, String targetUrl) {
        if (!LOG.isDebugEnabled()) {
            return;
        }
        boolean transactional =
                !isNoReply(req) && !isNoTran(req) && transactionCoordinator.isTransactional(req.getXid());
        LOG.debug(
                "[CASUAL-GATEWAY-PROXY] Service [{}] matched proxy stub [{}] -> pure TCP forwarding to {} (flags={}, transactional={}, timeoutNs={})",
                sanitizeLog(serviceName),
                stub.getId(),
                sanitizeLog(targetUrl),
                CasualProtocolConfig.safeXatmiFlags(req),
                transactional,
                req.getTimeout());
    }

    private CasualServiceCallReplyMessage handleUnmatchedService(
            CasualServiceCallRequestMessage req, ImmutableRequest wiremockRequest) {
        String serviceName = req.getServiceName();
        String bufferType = resolveUnmatchedBufferType(req);
        if (!CasualBufferUtils.isJsonType(bufferType) && !CasualBufferUtils.isCStringType(bufferType)) {
            LOG.error(
                    "[CASUAL-GATEWAY-INVALID-TYPE] Service [{}] bufferType [{}] unmatched without proxy. Returning TPEITYPE.",
                    sanitizeLog(serviceName),
                    sanitizeLog(bufferType));
            storePort.recordServeEvent(
                    CasualHttpMediation.buildUnmatchedServeEvent(wiremockRequest, ErrorState.TPEITYPE));
            return CasualHttpMediation.buildErrorReply(req, ErrorState.TPEITYPE);
        }
        LOG.error(
                "[CASUAL-GATEWAY-NOTFOUND] Service [{}] unmatched in WireMock stubs. Returning TPENOENT.",
                sanitizeLog(serviceName));
        storePort.recordServeEvent(CasualHttpMediation.buildUnmatchedServeEvent(wiremockRequest, ErrorState.TPENOENT));
        return CasualHttpMediation.buildErrorReply(req, ErrorState.TPENOENT);
    }

    private static String resolveUnmatchedBufferType(CasualServiceCallRequestMessage req) {
        if (req.getServiceBuffer() != null && !req.getServiceBuffer().isEmpty()) {
            return req.getServiceBuffer().getType();
        }
        return "JSON";
    }

    private CasualServiceCallReplyMessage executePureCasualProxy(
            CasualServiceCallRequestMessage req, StubMapping stub, ImmutableRequest wiremockRequest, String targetUrl) {
        String serviceName = req.getServiceName() != null ? req.getServiceName() : "";
        UUID execution = req.getExecution();
        String cycleKey = execution != null ? execution + ":" + serviceName : null;
        if (cycleKey != null && !inFlightProxyCalls.add(cycleKey)) {
            LOG.warn(
                    "[CASUAL-GATEWAY-LOOP] Detected proxy routing cycle for service [{}] (execution={}) -> failing fast with TPENOENT",
                    sanitizeLog(serviceName),
                    execution);
            storePort.recordServeEvent(
                    CasualHttpMediation.buildUnmatchedServeEvent(wiremockRequest, ErrorState.TPENOENT));
            return CasualHttpMediation.buildErrorReply(req, ErrorState.TPENOENT);
        }
        try {
            CasualEndpointUri endpoint = CasualEndpointUri.parse(targetUrl);
            CasualClient client = upstreamClientPool.getOrConnect(endpoint);
            enlistIfTransactional(req, client);

            CasualServiceCallReplyMessage upstreamReply = client.forwardServiceCall(req);
            storePort.recordServeEvent(
                    CasualHttpMediation.buildProxiedServeEvent(stub, wiremockRequest, targetUrl, upstreamReply));
            return upstreamReply;
        } catch (Exception e) {
            LOG.error(
                    "[CASUAL-GATEWAY-UPSTREAM-FAIL] Failed to proxy Casual call [{}] to {}: {}",
                    sanitizeLog(serviceName),
                    sanitizeLog(targetUrl),
                    sanitizeLog(e.getMessage()),
                    e);
            return CasualHttpMediation.buildErrorReply(req, ErrorState.TPESVCERR);
        } finally {
            if (cycleKey != null) {
                inFlightProxyCalls.remove(cycleKey);
            }
        }
    }

    private void enlistIfTransactional(CasualServiceCallRequestMessage req, CasualClient client) {
        if (!isNoReply(req) && !isNoTran(req) && transactionCoordinator.isTransactional(req.getXid())) {
            transactionCoordinator.enlistUpstreamClient(req.getXid(), client);
        }
    }

    private static String sanitizeLog(String value) {
        return Objects.requireNonNullElse(value, "").replaceAll("[\r\n]", "");
    }

    private static boolean isNoReply(CasualServiceCallRequestMessage req) {
        return CasualProtocolConfig.safeXatmiFlags(req).isSet(AtmiFlags.TPNOREPLY);
    }

    private static boolean isNoTran(CasualServiceCallRequestMessage req) {
        return CasualProtocolConfig.safeXatmiFlags(req).isSet(AtmiFlags.TPNOTRAN);
    }

    @Override
    public CasualTransactionResourcePrepareReplyMessage prepare(CasualTransactionResourcePrepareRequestMessage req) {
        return transactionCoordinator.prepare(req);
    }

    @Override
    public CasualTransactionResourceCommitReplyMessage commit(CasualTransactionResourceCommitRequestMessage req) {
        queueStore.commit(req.getXid());
        return transactionCoordinator.commit(req);
    }

    @Override
    public CasualTransactionResourceRollbackReplyMessage rollback(CasualTransactionResourceRollbackRequestMessage req) {
        queueStore.rollback(req.getXid());
        return transactionCoordinator.rollback(req);
    }

    @Override
    public CasualEnqueueReplyMessage enqueue(CasualEnqueueRequestMessage req, ProtocolVersion version) {
        ImmutableRequest probeReq = CasualHttpMediation.buildQueueEnqueueProbeRequest(storePort.getBaseUrl(), req);
        CasualEnqueueReplyMessage reply = queueStore.enqueue(req, version);
        int statusCode = 200;
        String jsonPayload = CasualBufferUtils.extractPayload(
                req.getMessage() != null ? req.getMessage().getPayload() : null);
        ServeEvent event = CasualHttpMediation.buildQueueServeEvent(
                probeReq, statusCode, jsonPayload != null ? jsonPayload : "{}", req.getQueueName(), "enqueue");
        storePort.recordServeEvent(event);
        return reply;
    }

    @Override
    public CasualDequeueReplyMessage dequeue(CasualDequeueRequestMessage req, ProtocolVersion version) {
        ImmutableRequest probeReq = CasualHttpMediation.buildQueueDequeueProbeRequest(storePort.getBaseUrl(), req);
        CasualDequeueReplyMessage reply = queueStore.dequeue(req, version);
        int statusCode = 200;
        String body = "[]";
        if (reply.getMessages() != null && !reply.getMessages().isEmpty()) {
            body = CasualBufferUtils.extractPayload(reply.getMessages().get(0).getPayload());
        } else {
            statusCode = 204;
        }
        ServeEvent event = CasualHttpMediation.buildQueueServeEvent(
                probeReq, statusCode, body != null ? body : "[]", req.getQueueName(), "dequeue");
        storePort.recordServeEvent(event);
        return reply;
    }

    static String extractClientIp(SocketAddress remoteAddress) {
        if (!(remoteAddress instanceof InetSocketAddress inet)) {
            return null;
        }
        InetAddress addr = inet.getAddress();
        if (addr == null) {
            return null;
        }
        String hostAddr = addr.getHostAddress();
        if (hostAddr == null || hostAddr.isBlank()) {
            return null;
        }
        int zoneIdx = hostAddr.indexOf('%');
        return zoneIdx > 0 ? hostAddr.substring(0, zoneIdx) : hostAddr;
    }
}
