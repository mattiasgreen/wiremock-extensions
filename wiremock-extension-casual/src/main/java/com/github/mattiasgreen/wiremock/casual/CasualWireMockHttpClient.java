package com.github.mattiasgreen.wiremock.casual;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallReplyMessage;
import se.laz.casual.network.protocol.messages.service.CasualServiceCallRequestMessage;

/**
 * HTTP adapter between {@link CasualWireMockGateway} and WireMock's stub and Admin API endpoints.
 */
final class CasualWireMockHttpClient {

    private static final Logger LOG = LoggerFactory.getLogger(CasualWireMockHttpClient.class);

    private final String wireMockBaseUrl;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    CasualWireMockHttpClient(String wireMockBaseUrl, int connectTimeoutSeconds) {
        this.wireMockBaseUrl = wireMockBaseUrl.replaceAll("/+$", "");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
                .build();
        this.objectMapper = new ObjectMapper();
    }

    Set<String> queryLocalWireMockServices() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(wireMockBaseUrl + "/__admin/mappings"))
                    .GET()
                    .timeout(Duration.ofSeconds(2))
                    .build();
            HttpResponse<String> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                Map<?, ?> root = objectMapper.readValue(response.body(), Map.class);
                return CasualWireMockStubMapper.extractLocalServiceNames(root);
            }
        } catch (IOException | InterruptedException e) {
            LOG.debug("Could not query WireMock mappings for discovery: {}", sanitizeForLog(e.getMessage()));
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        return Collections.emptySet();
    }

    HttpResponse<String> dispatchServiceCall(
            CasualServiceCallRequestMessage req,
            String serviceName,
            String bufferType,
            boolean isJson,
            String executionId,
            String requestPayload)
            throws IOException, InterruptedException {
        String wireMockUrl = wireMockBaseUrl + CasualWireMockMapper.CASUAL_SERVICE_PREFIX + serviceName;
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                .uri(URI.create(wireMockUrl))
                .header("Content-Type", isJson ? "application/json" : "application/octet-stream")
                .header("X-Casual-Service", serviceName)
                .header("X-Casual-Buffer-Type", bufferType)
                .header("X-Casual-Execution", executionId);

        if (CasualWireMockTransactionCoordinator.isTransactional(req.getXid())) {
            requestBuilder.header("X-Casual-Xid", req.getXid().toString());
        }

        HttpRequest httpRequest = requestBuilder
                .POST(HttpRequest.BodyPublishers.ofString(requestPayload, StandardCharsets.UTF_8))
                .build();
        return httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    void recordStubToWireMock(
            String serviceName,
            String requestPayload,
            String replyPayload,
            CasualServiceCallRequestMessage req,
            CasualServiceCallReplyMessage upstreamReply) {
        try {
            String replyType = CasualWireMockMapper.resolveBufferType(upstreamReply.getServiceBuffer());
            Map<String, Object> mapping = CasualWireMockStubMapper.buildRecordedStubMapping(
                    serviceName, requestPayload, replyPayload, req, upstreamReply);
            String json = objectMapper.writeValueAsString(mapping);
            HttpRequest recordRequest = HttpRequest.newBuilder()
                    .uri(URI.create(wireMockBaseUrl + "/__admin/mappings"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> recordResponse =
                    httpClient.send(recordRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (recordResponse.statusCode() >= 200 && recordResponse.statusCode() < 300) {
                LOG.debug(
                        "[CASUAL-GATEWAY-RECORD] Successfully recorded stub for [{}] (bufferType={})",
                        sanitizeForLog(serviceName),
                        sanitizeForLog(replyType));
            } else {
                LOG.warn(
                        "[CASUAL-GATEWAY-RECORD] Failed to record stub for [{}] - HTTP status {}",
                        sanitizeForLog(serviceName),
                        recordResponse.statusCode());
            }
        } catch (IOException | InterruptedException e) {
            LOG.warn(
                    "[CASUAL-GATEWAY-RECORD] Exception recording stub for [{}]: {}",
                    sanitizeForLog(serviceName),
                    sanitizeForLog(e.getMessage()));
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String sanitizeForLog(String value) {
        return value == null ? "" : value.replace('\r', '_').replace('\n', '_');
    }
}
