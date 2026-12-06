package com.github.mattiasgreen.wiremock.casual;

import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.io.IOException;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.api.buffer.CasualBufferUtils;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.network.protocol.messages.CasualNWMessage;
import se.laz.casual.client.CasualTcpClient;
import se.laz.casual.network.messages.domain.TransactionType;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage;
import se.laz.casual.network.protocol.messages.domain.Service;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;
import se.laz.casual.server.CasualServer;
import se.laz.casual.server.CasualTransactionHandler;

/**
 * Super-lightweight in-process Casual Domain Gateway server for WireMock.
 * Listens on a TCP port and bridges Casual XATMI protocol messages
 * to WireMock HTTP stubbing endpoints without requiring Jakarta EE.
 * <p>
 * Supports transparent proxy forwarding to an upstream Casual domain when
 * stubs are unmatched, upstream domain discovery aggregation, Base64 non-JSON
 * buffer handling, fail-fast mechanics, and 2PC/XA transaction pass-through.
 */
public class CasualWireMockGateway implements AutoCloseable, CasualTransactionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(CasualWireMockGateway.class);

    private final int port;
    private volatile String upstreamHost;
    private volatile int upstreamPort;
    private volatile boolean upstreamEnabled;
    private volatile boolean recordStubs;
    private volatile boolean recordFaults;
    private volatile boolean recordNotFound;
    private final int upstreamTimeoutSeconds;
    private final UUID domainId;
    private final String domainName;
    private final CasualWireMockHttpClient wireMockHttpClient;
    private final CasualWireMockTransactionCoordinator transactionCoordinator;

    private final Map<String, CasualServiceCallRequestMessage> inFlightRequests = new ConcurrentHashMap<>();

    private CasualServer server;
    private CasualTcpClient upstreamClient;

    public CasualWireMockGateway(int port, String wireMockBaseUrl) {
        this(port, wireMockBaseUrl, null, 0, false, true, false);
    }

    public CasualWireMockGateway(
            int port, String wireMockBaseUrl, String upstreamHost, int upstreamPort, boolean recordStubs) {
        this(port, wireMockBaseUrl, upstreamHost, upstreamPort, recordStubs, true, false);
    }

    public CasualWireMockGateway(
            int port,
            String wireMockBaseUrl,
            String upstreamHost,
            int upstreamPort,
            boolean recordStubs,
            boolean recordFaults) {
        this(port, wireMockBaseUrl, upstreamHost, upstreamPort, recordStubs, recordFaults, false);
    }

    public CasualWireMockGateway(
            int port,
            String wireMockBaseUrl,
            String upstreamHost,
            int upstreamPort,
            boolean recordStubs,
            boolean recordFaults,
            boolean recordNotFound) {
        this(
                port,
                wireMockBaseUrl,
                upstreamHost,
                upstreamPort,
                recordStubs,
                recordFaults,
                recordNotFound,
                resolveDefaultTimeout());
    }

    public CasualWireMockGateway(
            int port,
            String wireMockBaseUrl,
            String upstreamHost,
            int upstreamPort,
            boolean recordStubs,
            boolean recordFaults,
            boolean recordNotFound,
            int upstreamTimeoutSeconds) {
        this.port = port;
        this.upstreamHost = upstreamHost;
        this.upstreamPort = upstreamPort;
        this.upstreamEnabled = isUpstreamConfigured(upstreamHost, upstreamPort);
        this.recordStubs = recordStubs;
        this.recordFaults = recordFaults;
        this.recordNotFound = recordNotFound;
        this.upstreamTimeoutSeconds = upstreamTimeoutSeconds > 0 ? upstreamTimeoutSeconds : resolveDefaultTimeout();
        this.domainId = UUID.randomUUID();
        this.domainName = "wiremock-casual-domain";
        this.wireMockHttpClient = new CasualWireMockHttpClient(wireMockBaseUrl, this.upstreamTimeoutSeconds);
        this.transactionCoordinator = new CasualWireMockTransactionCoordinator();
    }

    private static boolean isUpstreamConfigured(String host, int port) {
        return host != null && !host.isBlank() && port > 0;
    }

    private static int resolveDefaultTimeout() {
        return Integer.getInteger(CasualTcpClient.TIMEOUT_PROPERTY, CasualTcpClient.DEFAULT_TIMEOUT_SECONDS);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private int port = 0;
        private String wireMockBaseUrl;
        private String upstreamHost;
        private int upstreamPort = 0;
        private boolean upstreamEnabled = true;
        private boolean recordStubs = false;
        private boolean recordFaults = true;
        private boolean recordNotFound = false;
        private int upstreamTimeoutSeconds = 0;
        private CasualProxyTransformer proxyTransformer;

        public Builder port(int port) {
            this.port = port;
            return this;
        }

        public Builder wireMockBaseUrl(String wireMockBaseUrl) {
            this.wireMockBaseUrl = wireMockBaseUrl;
            return this;
        }

        public Builder upstream(String host, int port) {
            this.upstreamHost = host;
            this.upstreamPort = port;
            return this;
        }

        public Builder upstreamEnabled(boolean upstreamEnabled) {
            this.upstreamEnabled = upstreamEnabled;
            return this;
        }

        public Builder recordStubs(boolean recordStubs) {
            this.recordStubs = recordStubs;
            return this;
        }

        public Builder recordFaults(boolean recordFaults) {
            this.recordFaults = recordFaults;
            return this;
        }

        public Builder recordNotFound(boolean recordNotFound) {
            this.recordNotFound = recordNotFound;
            return this;
        }

        public Builder upstreamTimeoutSeconds(int seconds) {
            this.upstreamTimeoutSeconds = seconds;
            return this;
        }

        public Builder proxyTransformer(CasualProxyTransformer proxyTransformer) {
            this.proxyTransformer = proxyTransformer;
            return this;
        }

        public CasualWireMockGateway build() {
            if (wireMockBaseUrl == null || wireMockBaseUrl.isBlank()) {
                throw new IllegalStateException("wireMockBaseUrl must be specified");
            }
            CasualWireMockGateway gateway = new CasualWireMockGateway(
                    port,
                    wireMockBaseUrl,
                    upstreamHost,
                    upstreamPort,
                    recordStubs,
                    recordFaults,
                    recordNotFound,
                    upstreamTimeoutSeconds);
            gateway.setUpstreamEnabled(upstreamEnabled && isUpstreamConfigured(upstreamHost, upstreamPort));
            if (proxyTransformer != null) {
                proxyTransformer.setGateway(gateway);
            }
            return gateway;
        }
    }

    public synchronized void start() throws InterruptedException {
        server = CasualServer.builder()
                .port(port)
                .domainId(domainId)
                .domainName(domainName)
                .discoveryHandler(this::handleDiscovery)
                .serviceHandler(this::handleServiceCall)
                .transactionHandler(this)
                .build();
        server.start();
        LOG.info("CasualWireMockGateway listening on TCP port {}", server.getPort());
    }

    public synchronized int getPort() {
        return server != null ? server.getPort() : port;
    }

    public synchronized boolean isRunning() {
        return server != null && server.isRunning();
    }

    public boolean hasUpstream() {
        return upstreamEnabled && isUpstreamConfigured(upstreamHost, upstreamPort);
    }

    public synchronized void setUpstream(String host, int port, boolean enabled) {
        this.upstreamHost = host;
        this.upstreamPort = port;
        this.upstreamEnabled = enabled;
        closeUpstreamClientQuietly("Error closing existing upstream client during reconnect", false);
    }

    public void setUpstreamEnabled(boolean enabled) {
        this.upstreamEnabled = enabled;
    }

    public boolean isUpstreamEnabled() {
        return upstreamEnabled;
    }

    public String getUpstreamHost() {
        return upstreamHost;
    }

    public int getUpstreamPort() {
        return upstreamPort;
    }

    public boolean isRecordStubs() {
        return recordStubs;
    }

    public void setRecordStubs(boolean recordStubs) {
        this.recordStubs = recordStubs;
    }

    public boolean isRecordFaults() {
        return recordFaults;
    }

    public void setRecordFaults(boolean recordFaults) {
        this.recordFaults = recordFaults;
    }

    public boolean isRecordNotFound() {
        return recordNotFound;
    }

    public void setRecordNotFound(boolean recordNotFound) {
        this.recordNotFound = recordNotFound;
    }

    public int getUpstreamTimeoutSeconds() {
        return upstreamTimeoutSeconds;
    }

    private synchronized CasualTcpClient getUpstreamClient() throws Exception {
        if (upstreamClient == null || !upstreamClient.isConnected()) {
            if (upstreamClient != null) {
                upstreamClient.close();
            }
            upstreamClient =
                    new CasualTcpClient(upstreamHost, upstreamPort, domainId, domainName, upstreamTimeoutSeconds);
            upstreamClient.connect();
        }
        return upstreamClient;
    }

    @Override
    public synchronized void close() {
        closeUpstreamClientQuietly("Failed to cleanly close upstream client", true);
        if (server != null) {
            server.close();
            server = null;
        }
        LOG.info("CasualWireMockGateway stopped");
    }

    private void closeUpstreamClientQuietly(String message, boolean warn) {
        if (upstreamClient == null) {
            return;
        }
        try {
            upstreamClient.close();
        } catch (Exception e) {
            if (warn) {
                LOG.warn(message, e);
            } else {
                LOG.debug(message, e);
            }
        }
        upstreamClient = null;
    }

    private List<Service> handleDiscovery(List<String> requestedNames) {
        Map<String, Service> aggregated = new LinkedHashMap<>();
        discoverUpstreamServices(requestedNames, aggregated);
        for (String stubName : wireMockHttpClient.queryLocalWireMockServices()) {
            aggregated.putIfAbsent(stubName, Service.of(stubName, "wiremock-stub", TransactionType.AUTOMATIC));
        }
        if (requestedNames != null) {
            for (String name : requestedNames) {
                aggregated.putIfAbsent(name, Service.of(name, "wiremock-category", TransactionType.AUTOMATIC));
            }
        }
        LOG.debug("[CASUAL-GATEWAY-DISCOVERY] Returning {} discovered service(s) to client", aggregated.size());
        return new ArrayList<>(aggregated.values());
    }

    private void discoverUpstreamServices(List<String> requestedNames, Map<String, Service> aggregated) {
        if (!hasUpstream()) {
            return;
        }
        try {
            CasualTcpClient client = getUpstreamClient();
            List<String> namesToQuery = requestedNames != null ? requestedNames : Collections.emptyList();
            CasualDomainDiscoveryReplyMessage upstreamReply =
                    client.discoverServices(namesToQuery, upstreamTimeoutSeconds, TimeUnit.SECONDS);
            if (upstreamReply != null && upstreamReply.getServices() != null) {
                for (Service service : upstreamReply.getServices()) {
                    aggregated.put(service.getName(), service);
                }
                LOG.debug(
                        "[CASUAL-GATEWAY-DISCOVERY] Discovered {} service(s) from upstream Casual domain",
                        upstreamReply.getServices().size());
            }
        } catch (Exception e) {
            LOG.warn(
                    "[CASUAL-GATEWAY-DISCOVERY] Failed to query upstream for domain discovery: {}. "
                            + "Proceeding with local stubs. If this was a timeout, increase timeout using -D{}=<seconds>.",
                    e.getMessage(),
                    CasualTcpClient.TIMEOUT_PROPERTY);
        }
    }

    CasualServiceCallReplyMessage handleServiceCall(CasualServiceCallRequestMessage req) {
        String serviceName = req.getServiceName();
        ServiceBuffer requestBuffer = req.getServiceBuffer();
        String bufferType = CasualWireMockMapper.resolveBufferType(requestBuffer);
        boolean isJson = CasualBufferUtils.isJsonType(bufferType);
        byte[] rawBytes = CasualBufferUtils.toByteArray(requestBuffer);
        logInboundServiceCall(req, serviceName, bufferType, rawBytes);

        String requestPayload = CasualBufferUtils.extractPayload(requestBuffer);
        String executionId = (req.getExecution() != null ? req.getExecution() : UUID.randomUUID()).toString();

        HttpResponse<String> response =
                sendToWireMock(req, serviceName, bufferType, isJson, executionId, requestPayload);
        if (response == null) {
            return CasualWireMockMapper.buildErrorReply(req, ErrorState.TPESVCERR);
        }
        return routeWireMockResponse(req, serviceName, bufferType, isJson, rawBytes.length, requestPayload, response);
    }

    private void logInboundServiceCall(
            CasualServiceCallRequestMessage req, String serviceName, String bufferType, byte[] rawBytes) {
        if (LOG.isDebugEnabled()) {
            LOG.debug(
                    "[CASUAL-GATEWAY-INBOUND] Service [{}] bufferType [{}] size [{}] bytes, xid [{}] execution [{}]",
                    serviceName,
                    bufferType,
                    rawBytes.length,
                    req.getXid(),
                    req.getExecution());
        }
        if (LOG.isTraceEnabled()) {
            LOG.trace(
                    "[CASUAL-GATEWAY-HEX] Service [{}] payload hex:\n{}",
                    serviceName,
                    CasualBufferUtils.toHexDump(rawBytes, 128));
        }
    }

    private HttpResponse<String> sendToWireMock(
            CasualServiceCallRequestMessage req,
            String serviceName,
            String bufferType,
            boolean isJson,
            String executionId,
            String requestPayload) {
        inFlightRequests.put(executionId, req);
        try {
            return wireMockHttpClient.dispatchServiceCall(
                    req, serviceName, bufferType, isJson, executionId, requestPayload);
        } catch (IOException | InterruptedException e) {
            LOG.error("[CASUAL-GATEWAY-ERROR] Failed to dispatch Casual service call [{}] to WireMock", serviceName, e);
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        } finally {
            inFlightRequests.remove(executionId);
        }
    }

    private CasualServiceCallReplyMessage routeWireMockResponse(
            CasualServiceCallRequestMessage req,
            String serviceName,
            String bufferType,
            boolean isJson,
            int payloadLength,
            String requestPayload,
            HttpResponse<String> response) {
        if (response.headers().firstValue("Matched-Stub-Id").isPresent()) {
            if (LOG.isDebugEnabled()) {
                LOG.debug(
                        "[CASUAL-GATEWAY-MATCH] Service [{}] matched WireMock stub [{}] status [{}]",
                        serviceName,
                        response.headers().firstValue("Matched-Stub-Id").orElse("unknown"),
                        response.statusCode());
            }
            transactionCoordinator.recordLocalMatch(req.getXid());
            transactionCoordinator.recordVoteOverrides(response, req.getXid());
            return CasualWireMockMapper.buildMatchedReply(req, response);
        }
        if (hasUpstream()) {
            if (LOG.isDebugEnabled()) {
                LOG.debug(
                        "[CASUAL-GATEWAY-UNMATCHED] Service [{}] unmatched in WireMock. Forwarding to upstream {}:{}",
                        serviceName,
                        upstreamHost,
                        upstreamPort);
            }
            return forwardToUpstream(req, serviceName, requestPayload);
        }
        return rejectUnmatchedServiceCall(req, serviceName, bufferType, isJson, payloadLength);
    }

    private CasualServiceCallReplyMessage rejectUnmatchedServiceCall(
            CasualServiceCallRequestMessage req,
            String serviceName,
            String bufferType,
            boolean isJson,
            int payloadLength) {
        if (!isJson) {
            LOG.error(
                    "[CASUAL-GATEWAY-REJECT] Service [{}] received non-JSON buffer [{}] ({} bytes) with no matching stub and no upstream proxy. "
                            + "Failing fast with ErrorState.TPEITYPE.",
                    serviceName,
                    bufferType,
                    payloadLength);
            return CasualWireMockMapper.buildErrorReply(req, ErrorState.TPEITYPE);
        }
        LOG.error(
                "[CASUAL-GATEWAY-NOTFOUND] Service [{}] unmatched in WireMock and no upstream configured. Returning TPENOENT.",
                serviceName);
        return CasualWireMockMapper.buildErrorReply(req, ErrorState.TPENOENT);
    }

    /**
     * Invoked in-process by {@link CasualProxyTransformer} when WireMock matches an active
     * Casual proxy stub ({@code metadata.mode = "proxy"}). Forwards the request to the upstream
     * Casual TCP server and returns the upstream reply as a WireMock {@link ResponseDefinition}
     * so it is logged as {@code PROXIED} in the WireMock Request Journal.
     */
    ResponseDefinition proxyServeEventToUpstream(ServeEvent serveEvent) {
        String executionId = serveEvent.getRequest().getHeader("X-Casual-Execution");
        CasualServiceCallRequestMessage req = executionId != null ? inFlightRequests.get(executionId) : null;
        String serviceName = CasualWireMockMapper.resolveServiceName(serveEvent);
        String body = serveEvent.getRequest().getBodyAsString();
        String requestPayload = body != null ? body : "";
        if (req == null) {
            req = CasualWireMockMapper.buildSyntheticRequest(domainName, serviceName, requestPayload);
        }
        CasualServiceCallReplyMessage upstreamReply = forwardToUpstream(req, serviceName, requestPayload);
        return CasualWireMockMapper.toResponseDefinition(upstreamReply);
    }

    private CasualServiceCallReplyMessage forwardToUpstream(
            CasualServiceCallRequestMessage req, String serviceName, String requestPayload) {
        try {
            transactionCoordinator.recordUpstreamEnlistment(req.getXid());
            CasualTcpClient client = getUpstreamClient();
            CasualServiceCallRequestMessage upstreamReq =
                    CasualWireMockMapper.normalizeRequestForVersion(req, client.getProtocolVersion());
            CasualNWMessage<CasualServiceCallReplyMessage> upstreamReplyMsg =
                    client.sendAndReceive(upstreamReq.getType(), upstreamReq, upstreamTimeoutSeconds, TimeUnit.SECONDS);
            CasualServiceCallReplyMessage upstreamReply = upstreamReplyMsg.getMessage();

            if (recordStubs && isRecordableErrorState(upstreamReply.getError())) {
                String replyPayload = CasualBufferUtils.extractPayload(upstreamReply.getServiceBuffer());
                wireMockHttpClient.recordStubToWireMock(serviceName, requestPayload, replyPayload, req, upstreamReply);
            }
            return upstreamReply;
        } catch (Exception e) {
            LOG.error(
                    "[CASUAL-GATEWAY-UPSTREAM-FAIL] Failed to forward Casual service call [{}] to upstream {}:{}: {}",
                    serviceName,
                    upstreamHost,
                    upstreamPort,
                    e.getMessage(),
                    e);
            return CasualWireMockMapper.buildErrorReply(req, ErrorState.TPESVCERR);
        }
    }

    private boolean isRecordableErrorState(ErrorState errorState) {
        return errorState == ErrorState.OK
                || (recordFaults && errorState == ErrorState.TPESVCFAIL)
                || (recordNotFound && errorState == ErrorState.TPENOENT);
    }

    @Override
    public CasualTransactionResourcePrepareReplyMessage prepare(CasualTransactionResourcePrepareRequestMessage req) {
        return transactionCoordinator.prepare(req, hasUpstream(), this::getUpstreamClient, upstreamTimeoutSeconds);
    }

    @Override
    public CasualTransactionResourceCommitReplyMessage commit(CasualTransactionResourceCommitRequestMessage req) {
        return transactionCoordinator.commit(req, hasUpstream(), this::getUpstreamClient, upstreamTimeoutSeconds);
    }

    @Override
    public CasualTransactionResourceRollbackReplyMessage rollback(CasualTransactionResourceRollbackRequestMessage req) {
        return transactionCoordinator.rollback(req, hasUpstream(), this::getUpstreamClient, upstreamTimeoutSeconds);
    }

    public int getPrepareVoteOverridesSize() {
        return transactionCoordinator.getPrepareVoteOverridesSize();
    }

    public int getCommitVoteOverridesSize() {
        return transactionCoordinator.getCommitVoteOverridesSize();
    }

    public int getRollbackVoteOverridesSize() {
        return transactionCoordinator.getRollbackVoteOverridesSize();
    }
}
