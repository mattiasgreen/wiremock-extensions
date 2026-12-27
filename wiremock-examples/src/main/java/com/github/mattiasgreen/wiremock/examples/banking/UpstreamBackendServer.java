package com.github.mattiasgreen.wiremock.examples.banking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.casual.CasualBufferUtils;
import com.github.mattiasgreen.wiremock.casual.CasualServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.transaction.xa.Xid;
import se.laz.casual.api.buffer.type.JsonBuffer;
import se.laz.casual.api.buffer.type.ServiceBuffer;
import se.laz.casual.api.flags.ErrorState;
import se.laz.casual.api.flags.TransactionState;
import se.laz.casual.api.xa.XAReturnCode;
import se.laz.casual.api.xa.XID;
import se.laz.casual.network.ProtocolVersion;
import se.laz.casual.network.messages.domain.TransactionType;
import se.laz.casual.network.protocol.messages.domain.Service;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceCommitRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourcePrepareRequestMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackReplyMessage;
import se.laz.casual.network.protocol.messages.transaction.CasualTransactionResourceRollbackRequestMessage;

/**
 * Node 3 (Server B — All-in-One Upstream Backend):
 * Hosts both the live HTTP backend services (Case Management API and CRM API)
 * and the live Casual XATMI + 2PC/XA Billing Platform server ({@code billing/charge}).
 */
public final class UpstreamBackendServer implements CasualServer.TransactionHandler, AutoCloseable {

    private static final String DEFAULT_PRODUCT = "PLATINUM-CREDIT";
    private static final String DEFAULT_CUSTOMER = "CUST-42";
    private static final String DEFAULT_CASE = "CASE-1001";
    private static final double DEFAULT_AMOUNT = 299.00;
    private static final String UPSTREAM_NODE = "upstream-server-B";

    private record BillingParams(double amount, String productCode, String customerId, String caseId) {}

    private final HttpServer httpServer;
    private final ExecutorService executor;
    private final CasualServer casualServer;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final AtomicInteger caseApiCallCount = new AtomicInteger();
    private final AtomicInteger crmApiCallCount = new AtomicInteger();
    private final AtomicInteger billingCasualCallCount = new AtomicInteger();

    private final Set<Xid> activeBranchXids = ConcurrentHashMap.newKeySet();
    private final Set<Xid> preparedXids = ConcurrentHashMap.newKeySet();
    private final Set<Xid> committedXids = ConcurrentHashMap.newKeySet();
    private final Set<Xid> rolledBackXids = ConcurrentHashMap.newKeySet();

    private volatile boolean running;

    /**
     * Creates a new all-in-one upstream backend server with dynamic HTTP and Casual TCP ports.
     *
     * @throws IOException if the HTTP server cannot bind to an ephemeral port
     */
    public UpstreamBackendServer() throws IOException {
        this.httpServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.executor = Executors.newCachedThreadPool();
        this.httpServer.setExecutor(this.executor);
        registerHttpRoutes();

        this.casualServer = CasualServer.builder()
                .port(0)
                .domainId(UUID.randomUUID())
                .domainName("banking-upstream-server-b")
                .discoveryHandler(this::handleDiscovery)
                .serviceHandler(this::handleCasualServiceCall)
                .transactionHandler(this)
                .build();
    }

    /**
     * Starts both the HTTP backend server and the Casual TCP server.
     *
     * @throws InterruptedException if Casual server startup is interrupted
     */
    public synchronized void start() throws InterruptedException {
        if (running) {
            return;
        }
        httpServer.start();
        casualServer.start();
        running = true;
    }

    public int getHttpPort() {
        return httpServer.getAddress().getPort();
    }

    public String getHttpBaseUrl() {
        return "http://127.0.0.1:" + getHttpPort();
    }

    public int getCasualPort() {
        return casualServer.getPort();
    }

    public int getCaseApiCallCount() {
        return caseApiCallCount.get();
    }

    public int getCrmApiCallCount() {
        return crmApiCallCount.get();
    }

    public int getBillingCasualCallCount() {
        return billingCasualCallCount.get();
    }

    public Set<Xid> getPreparedXids() {
        return Collections.unmodifiableSet(preparedXids);
    }

    public Set<Xid> getCommittedXids() {
        return Collections.unmodifiableSet(committedXids);
    }

    public Set<Xid> getRolledBackXids() {
        return Collections.unmodifiableSet(rolledBackXids);
    }

    public boolean isRunning() {
        return running;
    }

    private void registerHttpRoutes() {
        httpServer.createContext("/api/cases", this::handleCaseRoute);
        httpServer.createContext("/api/crm/customers/", this::handleCrmRoute);
    }

    private void handleCaseRoute(HttpExchange exchange) throws IOException {
        caseApiCallCount.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if (!"POST".equalsIgnoreCase(method)) {
            sendJson(exchange, 404, Map.of("error", "Unknown case route"));
            return;
        }
        if ("/api/cases".equals(path)) {
            handleCreateCase(exchange);
        } else if (path.endsWith("/offer")) {
            handleOfferCase(exchange, path);
        } else if (path.endsWith("/complete")) {
            handleCompleteCase(exchange, path);
        } else {
            sendJson(exchange, 404, Map.of("error", "Unknown case route"));
        }
    }

    private void handleCreateCase(HttpExchange exchange) throws IOException {
        JsonNode body = readJsonBody(exchange);
        String productCode = body.path("productCode").asText(DEFAULT_PRODUCT);
        String customerId = body.path("customerId").asText(DEFAULT_CUSTOMER);
        String caseId =
                ("CUST-99".equals(customerId) || "GREEN-AUTO-LOAN".equals(productCode)) ? "CASE-1002" : DEFAULT_CASE;
        sendJson(
                exchange,
                200,
                Map.of(
                        "caseId", caseId,
                        "customerId", customerId,
                        "productCode", productCode,
                        "status", "APPLICATION_RECEIVED",
                        "processedBy", UPSTREAM_NODE));
    }

    private void handleOfferCase(HttpExchange exchange, String path) throws IOException {
        JsonNode body = readJsonBody(exchange);
        double annualFee = body.path("annualFee").asDouble(DEFAULT_AMOUNT);
        int creditLimit = body.path("creditLimit").asInt(25000);
        String caseId = path.substring("/api/cases/".length(), path.lastIndexOf('/'));
        sendJson(
                exchange,
                200,
                Map.of(
                        "caseId", caseId,
                        "status", "OFFER_READY",
                        "annualFee", annualFee,
                        "creditLimit", creditLimit,
                        "processedBy", UPSTREAM_NODE));
    }

    private void handleCompleteCase(HttpExchange exchange, String path) throws IOException {
        String caseId = path.substring("/api/cases/".length(), path.lastIndexOf('/'));
        sendJson(exchange, 200, Map.of("caseId", caseId, "status", "PURCHASED", "processedBy", UPSTREAM_NODE));
    }

    private void handleCrmRoute(HttpExchange exchange) throws IOException {
        crmApiCallCount.incrementAndGet();
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if ("GET".equalsIgnoreCase(method) && path.endsWith("/kyc")) {
            handleCrmKyc(exchange, path);
        } else if ("GET".equalsIgnoreCase(method) && path.endsWith("/eligibility")) {
            handleCrmEligibility(exchange, path);
        } else if ("POST".equalsIgnoreCase(method) && path.endsWith("/sales")) {
            handleCrmSales(exchange);
        } else {
            sendJson(exchange, 404, Map.of("error", "Unknown CRM route"));
        }
    }

    private void handleCrmKyc(HttpExchange exchange, String path) throws IOException {
        String customerId = path.substring("/api/crm/customers/".length(), path.lastIndexOf('/'));
        sendJson(
                exchange,
                200,
                Map.of(
                        "customerId", customerId,
                        "fullName", "Eleanor Vance",
                        "kycStatus", "VERIFIED",
                        "riskTier", "LOW",
                        "processedBy", UPSTREAM_NODE));
    }

    private void handleCrmEligibility(HttpExchange exchange, String path) throws IOException {
        String customerId = path.substring("/api/crm/customers/".length(), path.lastIndexOf('/'));
        sendJson(
                exchange,
                200,
                Map.of(
                        "customerId",
                        customerId,
                        "doNotSell",
                        false,
                        "eligibleForPurchase",
                        true,
                        "segment",
                        "PREMIER",
                        "processedBy",
                        UPSTREAM_NODE));
    }

    private void handleCrmSales(HttpExchange exchange) throws IOException {
        JsonNode body = readJsonBody(exchange);
        String productCode = body.path("productCode").asText(DEFAULT_PRODUCT);
        String customerId = body.path("customerId").asText(DEFAULT_CUSTOMER);
        String salesRecordId = "CUST-99".equals(customerId) ? "SALE-5002" : "SALE-5001";
        sendJson(
                exchange,
                200,
                Map.of(
                        "customerId", customerId,
                        "salesRecordId", salesRecordId,
                        "productCode", productCode,
                        "status", "RECORDED",
                        "processedBy", UPSTREAM_NODE));
    }

    private JsonNode readJsonBody(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (body.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(body);
        } catch (JsonProcessingException ignored) {
            return objectMapper.createObjectNode();
        }
    }

    private void sendJson(HttpExchange exchange, int status, Map<String, Object> payload) throws IOException {
        byte[] bytes = objectMapper.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        String correlationId = exchange.getRequestHeaders().getFirst("X-Correlation-Id");
        if (correlationId != null && !correlationId.isBlank()) {
            String sanitized = correlationId.replace("\r", "").replace("\n", "");
            if (!sanitized.isBlank()) {
                exchange.getResponseHeaders().set("X-Correlation-Id", sanitized);
            }
        }
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private List<Service> handleDiscovery(List<String> serviceNames) {
        return serviceNames.stream()
                .map(name -> Service.of(name, "banking-billing", TransactionType.AUTOMATIC))
                .toList();
    }

    private CasualServiceCallReplyMessage handleCasualServiceCall(CasualServiceCallRequestMessage req) {
        billingCasualCallCount.incrementAndGet();
        if (req.getXid() != null && !XID.NULL_XID.equals(req.getXid())) {
            activeBranchXids.add(req.getXid());
        }

        BillingParams params = parseBillingParams(CasualBufferUtils.extractPayload(req.getServiceBuffer()));
        boolean isFielded = req.getServiceBuffer() != null
                && CasualBufferUtils.isFieldedType(req.getServiceBuffer().getType());
        ServiceBuffer replyBuffer =
                isFielded ? buildFieldedReply(params) : buildJsonReply(params, req.getServiceName());

        return CasualServiceCallReplyMessage.createBuilder()
                .setProtocolVersion(ProtocolVersion.VERSION_1_0)
                .setExecution(req.getExecution())
                .setXid(req.getXid())
                .setError(ErrorState.OK)
                .setTransactionState(TransactionState.TX_ACTIVE)
                .setServiceBuffer(replyBuffer)
                .build();
    }

    private BillingParams parseBillingParams(String reqPayload) {
        if (reqPayload == null || reqPayload.isBlank()) {
            return new BillingParams(DEFAULT_AMOUNT, DEFAULT_PRODUCT, DEFAULT_CUSTOMER, DEFAULT_CASE);
        }
        try {
            JsonNode node = objectMapper.readTree(reqPayload);
            double amount = firstDouble(node, "amount", "FLD_AMOUNT", DEFAULT_AMOUNT);
            String productCode = firstText(node, "productCode", "FLD_PRODUCT_CODE", DEFAULT_PRODUCT);
            String customerId = firstText(node, "customerId", "FLD_CUSTOMER_ID", DEFAULT_CUSTOMER);
            String caseId = extractCaseId(node);
            return new BillingParams(amount, productCode, customerId, caseId);
        } catch (JsonProcessingException ignored) {
            return new BillingParams(DEFAULT_AMOUNT, DEFAULT_PRODUCT, DEFAULT_CUSTOMER, DEFAULT_CASE);
        }
    }

    private static double firstDouble(JsonNode node, String primary, String fallback, double defaultValue) {
        if (node.has(primary)) {
            return node.path(primary).asDouble(defaultValue);
        }
        if (node.has(fallback)) {
            return node.path(fallback).asDouble(defaultValue);
        }
        return defaultValue;
    }

    private static String firstText(JsonNode node, String primary, String fallback, String defaultValue) {
        if (node.has(primary)) {
            return node.path(primary).asText(defaultValue);
        }
        if (node.has(fallback)) {
            return node.path(fallback).asText(defaultValue);
        }
        return defaultValue;
    }

    private static String extractCaseId(JsonNode node) {
        if (node.has("caseId")) {
            return node.path("caseId").asText(DEFAULT_CASE);
        }
        if (node.has("FLD_CASE_ID")) {
            return node.path("FLD_CASE_ID").asText(DEFAULT_CASE);
        }
        JsonNode archive = node.get("FML_ARCHIVE_JSON");
        if (archive != null && archive.has("caseId")) {
            return archive.get("caseId").asText(DEFAULT_CASE);
        }
        return DEFAULT_CASE;
    }

    private ServiceBuffer buildFieldedReply(BillingParams params) {
        String invoiceId = "CUST-99".equals(params.customerId()) ? "INV-9002" : "INV-9001";
        String archiveData = toJson(Map.of(
                "caseId", params.caseId(),
                "invoiceId", invoiceId,
                "processedBy", UPSTREAM_NODE));
        String encodedArchive = Base64.getEncoder().encodeToString(archiveData.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("FLD_INVOICE_ID", invoiceId);
        fields.put("FLD_CUSTOMER_ID", params.customerId());
        fields.put("FLD_AMOUNT", params.amount());
        fields.put("FLD_CURRENCY", "EUR");
        fields.put("FLD_STATUS", "CHARGED");
        fields.put("FLD_PRODUCT_CODE", params.productCode());
        fields.put("FML_ARCHIVE_JSON", encodedArchive);
        return CasualBufferUtils.wrapPayload("CFIELD/", toJson(fields));
    }

    private ServiceBuffer buildJsonReply(BillingParams params, String serviceName) {
        String invoiceId = "CUST-99".equals(params.customerId()) ? "INV-9002" : "INV-9001";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("invoiceId", invoiceId);
        payload.put("customerId", params.customerId());
        payload.put("amount", params.amount());
        payload.put("currency", "EUR");
        payload.put("status", "CHARGED");
        payload.put("productCode", params.productCode());
        payload.put("service", serviceName);
        payload.put("processedBy", UPSTREAM_NODE);
        return ServiceBuffer.of(JsonBuffer.of(toJson(payload)));
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException("Failed to serialize JSON payload", e);
        }
    }

    @Override
    public CasualTransactionResourcePrepareReplyMessage prepare(CasualTransactionResourcePrepareRequestMessage req) {
        preparedXids.add(req.getXid());
        return CasualTransactionResourcePrepareReplyMessage.of(
                req.getExecution(), req.getXid(), req.getResourceId(), XAReturnCode.XA_OK);
    }

    @Override
    public CasualTransactionResourceCommitReplyMessage commit(CasualTransactionResourceCommitRequestMessage req) {
        committedXids.add(req.getXid());
        activeBranchXids.remove(req.getXid());
        return CasualTransactionResourceCommitReplyMessage.of(
                req.getExecution(), req.getXid(), req.getResourceId(), XAReturnCode.XA_OK);
    }

    @Override
    public CasualTransactionResourceRollbackReplyMessage rollback(CasualTransactionResourceRollbackRequestMessage req) {
        rolledBackXids.add(req.getXid());
        activeBranchXids.remove(req.getXid());
        return CasualTransactionResourceRollbackReplyMessage.of(
                req.getExecution(), req.getXid(), req.getResourceId(), XAReturnCode.XA_OK);
    }

    @Override
    public synchronized void close() {
        if (!running) {
            return;
        }
        running = false;
        httpServer.stop(0);
        executor.shutdownNow();
        casualServer.close();
    }
}
