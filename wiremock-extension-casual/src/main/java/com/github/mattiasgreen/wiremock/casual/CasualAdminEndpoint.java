package com.github.mattiasgreen.wiremock.casual;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.mattiasgreen.wiremock.casual.core.CasualBufferType;
import com.github.mattiasgreen.wiremock.casual.core.CasualCodecRules;
import com.github.mattiasgreen.wiremock.casual.core.CasualMediationRules;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.network.protocol.messages.domain.CasualDomainDiscoveryReplyMessage;
import se.laz.casual.network.protocol.messages.domain.Service;

/**
 * Admin API Extension providing REST control plane endpoints under {@code /__admin/casual/*}
 * for querying/updating Casual gateway configuration, invoking services, and running discovery.
 */
public class CasualAdminEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "casual-admin-endpoint";
    private static final Logger LOG = LoggerFactory.getLogger(CasualAdminEndpoint.class);

    private final Supplier<CasualRegistry> registrySupplier;
    private final ObjectMapper objectMapper;

    public CasualAdminEndpoint() {
        this.registrySupplier = CasualRegistry::getInstance;
        this.objectMapper = new ObjectMapper();
    }

    public CasualAdminEndpoint(CasualRegistry registry) {
        Objects.requireNonNull(registry, "registry must not be null");
        this.registrySupplier = () -> registry;
        this.objectMapper = new ObjectMapper();
    }

    private CasualRegistry registry() {
        return registrySupplier.get();
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.GET, "/casual/config", (admin, serveEvent, pathParams) -> getConfigJson());
        router.add(
                RequestMethod.POST,
                "/casual/config",
                (admin, serveEvent, pathParams) ->
                        updateConfig(serveEvent.getRequest().getBodyAsString()));
        router.add(
                RequestMethod.PUT,
                "/casual/config",
                (admin, serveEvent, pathParams) ->
                        updateConfig(serveEvent.getRequest().getBodyAsString()));
        router.add(RequestMethod.POST, "/casual/reset", (admin, serveEvent, pathParams) -> resetConfig());
        router.add(
                RequestMethod.POST,
                "/casual/call",
                (admin, serveEvent, pathParams) ->
                        executeCasualCall(serveEvent.getRequest().getBodyAsString()));
        router.add(
                RequestMethod.POST,
                "/casual/discover",
                (admin, serveEvent, pathParams) ->
                        executeCasualDiscover(serveEvent.getRequest().getBodyAsString()));
    }

    private record CallRequestParams(
            String service,
            String payload,
            String bufferType,
            String host,
            int port,
            int timeoutSeconds,
            Charset charset,
            JsonNode headersNode) {}

    private ResponseDefinition executeCasualCall(String body) {
        if (body == null || body.isBlank()) {
            return errorResponse(400, "Request body must not be empty");
        }
        try {
            JsonNode root = objectMapper.readTree(body);
            String service = textField(root, "service", "").trim();
            if (service.isBlank()) {
                return errorResponse(400, "Missing required 'service' field in Casual call request");
            }
            CallRequestParams params = parseCallRequestParams(root, service);
            return invokeCasualCall(params);
        } catch (JsonProcessingException e) {
            return errorResponse(400, "Invalid JSON request: " + e.getMessage());
        }
    }

    private CallRequestParams parseCallRequestParams(JsonNode root, String service) {
        String payload = textField(root, "payload", "{}");
        String bufferType = textField(root, "bufferType", "JSON");
        String encoding = textField(root, "payloadEncoding", "").toLowerCase(Locale.ROOT);
        if ("hex".equals(encoding) && !payload.isBlank()) {
            payload = Base64.getEncoder().encodeToString(CasualBufferUtils.fromHex(payload));
            if (CasualBufferUtils.isJsonType(bufferType)) {
                bufferType = "X_OCTET";
            }
        }
        String host = resolveHost(root);
        int port = resolveTargetPort(host, intField(root, "port", 0));
        int timeout = normalizeTimeout(intField(root, "timeoutSeconds", CasualClient.DEFAULT_TIMEOUT_SECONDS));
        Charset charset = resolveCallCharset(root);
        JsonNode headersNode = root.has("headers") && root.get("headers").isObject() ? root.get("headers") : null;
        return new CallRequestParams(service, payload, bufferType, host, port, timeout, charset, headersNode);
    }

    private ResponseDefinition invokeCasualCall(CallRequestParams params) throws JsonProcessingException {
        try (CasualClient client = new CasualClient(params.host(), params.port(), params.timeoutSeconds())) {
            CasualCallResult result =
                    client.call(params.service(), params.bufferType(), params.payload(), params.charset());
            Map<String, Object> respMap = buildCallResponseMap(params, result);
            return jsonResponse(200, objectMapper.writeValueAsString(respMap));
        } catch (Exception e) {
            String safeMsg = sanitizeMessage(e.getMessage());
            LOG.warn("Failed executing Casual service call via Admin API: {}", safeMsg);
            return jsonResponse(200, objectMapper.writeValueAsString(buildCallFailureMap(params, safeMsg)));
        }
    }

    private Map<String, Object> buildCallResponseMap(CallRequestParams params, CasualCallResult result) {
        Map<String, Object> respMap = new LinkedHashMap<>();
        respMap.put("service", result.serviceName());
        respMap.put("errorState", result.errorState().name());
        respMap.put("errorCode", result.errorState().getValue());
        respMap.put("userCode", result.userCode());
        respMap.put("execution", result.execution() != null ? result.execution().toString() : "");
        respMap.put("bufferType", result.bufferType());
        respMap.put("payload", result.payload());
        respMap.put("durationMs", result.durationMs());
        respMap.put("success", result.isSuccess());
        respMap.put("isBinary", !result.isJson());
        respMap.put("sizeBytes", result.getBytes().length);
        if (!result.isJson()) {
            respMap.put("payloadHex", result.toHexDump(256));
        }
        respMap.put("headers", buildResponseHeaders(result));
        respMap.put("requestHeaders", buildRequestHeaders(params));
        return respMap;
    }

    private Map<String, String> buildResponseHeaders(CasualCallResult result) {
        CasualBufferType bufferType = result.resolvedBufferType();
        Map<String, String> responseHeaders = new LinkedHashMap<>();
        responseHeaders.put("Content-Type", bufferType.defaultContentType());
        responseHeaders.put("X-Casual-Error-State", result.errorState().name());
        responseHeaders.put("X-Casual-Buffer-Type", result.bufferType());
        if (result.userCode() != 0) {
            responseHeaders.put("X-Casual-User-Error", String.valueOf(result.userCode()));
        }
        if (result.execution() != null) {
            responseHeaders.put("X-Casual-Execution", result.execution().toString());
        }
        return responseHeaders;
    }

    private Map<String, String> buildRequestHeaders(CallRequestParams params) {
        CasualBufferType requestType = CasualBufferUtils.parseBufferTypeOrJson(params.bufferType());
        Map<String, String> requestHeaders = new LinkedHashMap<>();
        requestHeaders.put("Content-Type", requestType.defaultContentType());
        requestHeaders.put("X-Casual-Service", params.service());
        requestHeaders.put("X-Casual-Buffer-Type", params.bufferType());
        if (params.headersNode() != null) {
            params.headersNode()
                    .fields()
                    .forEachRemaining(entry ->
                            requestHeaders.put(entry.getKey(), entry.getValue().asText()));
        }
        return requestHeaders;
    }

    private Map<String, Object> buildCallFailureMap(CallRequestParams params, String safeMsg) {
        Map<String, Object> errMap = new LinkedHashMap<>();
        errMap.put("service", params.service());
        errMap.put("errorState", "TPESYSTEM");
        errMap.put("errorCode", -1);
        errMap.put("userCode", -1);
        errMap.put("execution", "");
        errMap.put("bufferType", params.bufferType());
        errMap.put("payload", "Casual call failed: " + safeMsg);
        errMap.put("durationMs", 0);
        errMap.put("success", false);
        return errMap;
    }

    private ResponseDefinition executeCasualDiscover(String body) {
        try {
            JsonNode root = (body != null && !body.isBlank()) ? objectMapper.readTree(body) : null;
            String host = root != null ? resolveHost(root) : "127.0.0.1";
            int port = resolveTargetPort(host, root != null ? intField(root, "port", 0) : 0);
            int timeout = normalizeTimeout(
                    root != null ? intField(root, "timeoutSeconds", CasualClient.DEFAULT_TIMEOUT_SECONDS) : 0);
            List<String> services = extractRequestedServices(root);
            return invokeCasualDiscover(host, port, timeout, services);
        } catch (JsonProcessingException e) {
            return errorResponse(400, "Invalid JSON request: " + e.getMessage());
        }
    }

    private ResponseDefinition invokeCasualDiscover(String host, int port, int timeout, List<String> services) {
        try (CasualClient client = new CasualClient(host, port, timeout)) {
            long startNanos = System.nanoTime();
            CasualDomainDiscoveryReplyMessage reply = client.discover(services);
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            Map<String, Object> respMap = new LinkedHashMap<>();
            respMap.put("domainName", reply.getDomainName());
            respMap.put(
                    "domainId",
                    reply.getDomainId() != null ? reply.getDomainId().toString() : "");
            respMap.put(
                    "services",
                    reply.getServices() != null
                            ? reply.getServices().stream().map(Service::getName).toList()
                            : List.of());
            respMap.put("durationMs", durationMs);
            return jsonResponse(200, objectMapper.writeValueAsString(respMap));
        } catch (Exception e) {
            return errorResponse(500, "Discovery failed: " + sanitizeMessage(e.getMessage()));
        }
    }

    private List<String> extractRequestedServices(JsonNode root) {
        List<String> services = new ArrayList<>();
        if (root != null && root.has("services") && root.get("services").isArray()) {
            for (JsonNode item : root.get("services")) {
                services.add(item.asText());
            }
        }
        return services;
    }

    private Charset resolveCallCharset(JsonNode root) {
        String explicitCharset = textField(root, "charset", "");
        String contentTypeCharset = "";
        if (explicitCharset.isBlank()
                && root.has("headers")
                && root.get("headers").isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = root.get("headers").fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                if ("x-casual-charset".equalsIgnoreCase(entry.getKey())) {
                    explicitCharset = entry.getValue().asText();
                } else if ("content-type".equalsIgnoreCase(entry.getKey())) {
                    contentTypeCharset = entry.getValue().asText();
                }
            }
        }
        return CasualBufferUtils.resolveCharset(explicitCharset, contentTypeCharset);
    }

    private int resolveTargetPort(String host, int requestedPort) {
        var gatewayOpt = registry().getGateway();
        int activePort = gatewayOpt.map(CasualWireMockGateway::getPort).orElse(CasualClient.DEFAULT_PORT);
        return CasualMediationRules.resolveGatewayPort(
                host, requestedPort, CasualConfiguration.DEFAULT_PORT, activePort, gatewayOpt.isPresent());
    }

    private ResponseDefinition getConfigJson() {
        try {
            CasualConfiguration config = registry().getConfig();
            Map<String, Object> map = config.toMap();
            map.put(
                    "running",
                    registry()
                            .getGateway()
                            .map(CasualWireMockGateway::isRunning)
                            .orElse(false));
            registry().getGateway().ifPresent(gw -> map.put("port", gw.getPort()));
            return jsonResponse(200, objectMapper.writeValueAsString(map));
        } catch (JsonProcessingException e) {
            LOG.error("Failed to serialize Casual configuration", e);
            return errorResponse(500, "Failed to read Casual configuration: " + e.getMessage());
        }
    }

    private ResponseDefinition updateConfig(String body) {
        if (body == null || body.isBlank()) {
            return errorResponse(400, "Request body must not be empty");
        }
        try {
            CasualConfiguration update = objectMapper.readValue(body, CasualConfiguration.class);
            CasualConfiguration updated = registry().updateConfig(update);
            Map<String, Object> map = updated.toMap();
            map.put(
                    "running",
                    registry()
                            .getGateway()
                            .map(CasualWireMockGateway::isRunning)
                            .orElse(false));
            return jsonResponse(200, objectMapper.writeValueAsString(map));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            String sanitizedMsg = sanitizeMessage(e.getMessage());
            LOG.warn("Failed to parse or apply Casual configuration update: {}", sanitizedMsg);
            return errorResponse(400, "Invalid Casual configuration: " + sanitizedMsg);
        }
    }

    private ResponseDefinition resetConfig() {
        registry().reset();
        return getConfigJson();
    }

    private ResponseDefinition jsonResponse(int status, String body) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body)
                .build();
    }

    ResponseDefinition errorResponse(int status, String message) {
        String safeMessage = message != null ? message : "Unknown error";
        String jsonBody;
        try {
            jsonBody = objectMapper.writeValueAsString(Map.of("error", safeMessage));
        } catch (JsonProcessingException e) {
            jsonBody = CasualCodecRules.formatJsonError(safeMessage);
        }
        return jsonResponse(status, jsonBody);
    }

    private static String resolveHost(JsonNode root) {
        String host = textField(root, "host", "127.0.0.1").trim();
        return host.isEmpty() ? "127.0.0.1" : host;
    }

    private static int normalizeTimeout(int timeout) {
        return timeout > 0 ? timeout : CasualClient.DEFAULT_TIMEOUT_SECONDS;
    }

    private static String textField(JsonNode root, String name, String fallback) {
        return root.hasNonNull(name) ? root.get(name).asText() : fallback;
    }

    private static int intField(JsonNode root, String name, int fallback) {
        return root.hasNonNull(name) ? root.get(name).asInt() : fallback;
    }

    private static String sanitizeMessage(String message) {
        return message != null ? CasualMediationRules.sanitizeLogValue(message) : "Unknown error";
    }
}
