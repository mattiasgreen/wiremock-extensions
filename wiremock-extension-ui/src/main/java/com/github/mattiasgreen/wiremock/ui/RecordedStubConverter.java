package com.github.mattiasgreen.wiremock.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.mattiasgreen.wiremock.ui.core.ProjectScope;
import com.github.mattiasgreen.wiremock.ui.core.StubLifecycleRules;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.common.Gzip;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Converts recorded {@link ServeEvent} instances into clean, production-grade {@link StubMapping}
 * definitions on the server side, with automated Base64/FML unfolding, JSONPath extraction, and
 * volatile field pruning.
 */
public final class RecordedStubConverter {

    public static final Set<String> DEFAULT_EXCLUDED_JSON_PATHS = Set.of(
            "$.CORRELATION_ID",
            "$.REQUEST_TIMESTAMP",
            "$.X-Correlation-Id",
            "$.traceparent",
            "CORRELATION_ID",
            "REQUEST_TIMESTAMP");

    public record SnapshotOptions(Set<String> excludedJsonPaths, boolean useEqualToJson) {
        public static SnapshotOptions defaults() {
            return new SnapshotOptions(DEFAULT_EXCLUDED_JSON_PATHS, false);
        }

        public boolean isExcluded(String fullPath, String key) {
            Set<String> allExcluded = new HashSet<>(DEFAULT_EXCLUDED_JSON_PATHS);
            if (excludedJsonPaths != null) {
                allExcluded.addAll(excludedJsonPaths);
            }
            return StubLifecycleRules.isExcludedJsonPath(allExcluded, fullPath, key);
        }
    }

    public record LeafPath(String path, String valueString) {}

    private RecordedStubConverter() {}

    /**
     * Converts a recorded {@link ServeEvent} into a configured {@link StubMapping}.
     */
    public static StubMapping convert(ServeEvent event, String targetProject, SnapshotOptions options) {
        if (event == null || event.getResponse() == null || event.getResponse().getStatus() <= 0) {
            return null;
        }

        SnapshotOptions opts = options != null ? options : SnapshotOptions.defaults();
        String method = event.getRequest().getMethod().getName();
        String url = event.getRequest().getUrl();

        RequestPatternBuilder reqPattern =
                RequestPatternBuilder.newRequestPattern(event.getRequest().getMethod(), WireMock.urlEqualTo(url));
        applyRequestBodyMatchers(reqPattern, event, opts);

        ResponseDefinitionBuilder respDef = buildResponseDefinition(event);
        boolean isCasualReq = url != null && url.startsWith("/__casual/services/");
        String stubName = StubLifecycleRules.buildRecordedStubName(
                isCasualReq,
                resolveCasualErrorState(event),
                method,
                event.getResponse().getStatus(),
                url);

        StubMapping stub = new StubMapping(reqPattern.build(), respDef.build());
        stub.setId(UUID.randomUUID());
        stub.setName(stubName);
        stub.setPriority(StubLifecycleRules.PRIORITY_ACTIVE_STUB);
        stub.setMetadata(buildMetadata(targetProject, isCasualReq));
        return stub;
    }

    /**
     * Parses byte payload as JSON and recursively unfolds any nested Base64-encoded JSON strings.
     */
    public static JsonNode tryParseAndNormalizeJson(byte[] bytes) {
        return RecordedJsonNormalizer.tryParseAndNormalizeJson(bytes);
    }

    private static void applyRequestBodyMatchers(
            RequestPatternBuilder reqPattern, ServeEvent event, SnapshotOptions opts) {
        byte[] reqBodyBytes = event.getRequest().getBody();
        if (reqBodyBytes == null || reqBodyBytes.length == 0) {
            return;
        }
        JsonNode normalizedJson = RecordedJsonNormalizer.tryParseAndNormalizeJson(reqBodyBytes);
        if (normalizedJson != null) {
            applyJsonRequestMatchers(reqPattern, normalizedJson, opts);
            return;
        }
        String reqBodyStr = event.getRequest().getBodyAsString();
        if (reqBodyStr != null && !reqBodyStr.isBlank()) {
            reqPattern.withRequestBody(WireMock.equalTo(reqBodyStr));
        } else {
            reqPattern.withRequestBody(WireMock.binaryEqualTo(reqBodyBytes));
        }
    }

    private static void applyJsonRequestMatchers(
            RequestPatternBuilder reqPattern, JsonNode normalizedJson, SnapshotOptions opts) {
        if (opts.useEqualToJson()) {
            JsonNode pruned = RecordedJsonNormalizer.pruneExcludedProperties(normalizedJson.deepCopy(), opts, "$");
            reqPattern.withRequestBody(
                    WireMock.equalToJson(RecordedJsonNormalizer.prettyPrintOrRaw(pruned), true, true));
            return;
        }
        List<LeafPath> leafPaths = new ArrayList<>();
        RecordedJsonNormalizer.collectLeafPaths(normalizedJson, "$", "", opts, leafPaths);
        if (leafPaths.isEmpty()) {
            reqPattern.withRequestBody(WireMock.equalToJson(normalizedJson.toString(), true, true));
            return;
        }
        for (LeafPath lp : leafPaths) {
            reqPattern.withRequestBody(WireMock.matchingJsonPath(lp.path(), WireMock.equalTo(lp.valueString())));
        }
    }

    private static ResponseDefinitionBuilder buildResponseDefinition(ServeEvent event) {
        ResponseDefinitionBuilder respDef = ResponseDefinitionBuilder.responseDefinition()
                .withStatus(event.getResponse().getStatus());
        String respBodyStr = extractResponseBodyString(event);
        if (respBodyStr != null && !respBodyStr.isEmpty()) {
            respDef.withBody(formatResponseBody(respBodyStr));
        }
        copyResponseHeaders(respDef, event);
        return respDef;
    }

    private static String extractResponseBodyString(ServeEvent event) {
        byte[] respBodyBytes = event.getResponse().getBody();
        if (respBodyBytes == null || respBodyBytes.length == 0) {
            return null;
        }
        return Gzip.isGzipped(respBodyBytes)
                ? Gzip.unGzipToString(respBodyBytes)
                : event.getResponse().getBodyAsString();
    }

    private static String formatResponseBody(String respBodyStr) {
        JsonNode normalizedResJson =
                RecordedJsonNormalizer.tryParseAndNormalizeJson(respBodyStr.getBytes(StandardCharsets.UTF_8));
        if (normalizedResJson == null) {
            return respBodyStr;
        }
        return RecordedJsonNormalizer.prettyPrintOrFallback(normalizedResJson, respBodyStr);
    }

    private static void copyResponseHeaders(ResponseDefinitionBuilder respDef, ServeEvent event) {
        if (event.getResponse().getHeaders() == null) {
            return;
        }
        for (HttpHeader header : event.getResponse().getHeaders().all()) {
            if (!StubLifecycleRules.isExcludedResponseHeader(header.key())) {
                respDef.withHeader(header.key(), header.firstValue());
            }
        }
    }

    private static String resolveCasualErrorState(ServeEvent event) {
        if (event.getResponse().getHeaders() != null) {
            HttpHeader errHeader = event.getResponse().getHeaders().getHeader("X-Casual-Error-State");
            if (errHeader.isPresent()) {
                return errHeader.firstValue();
            }
        }
        int status = event.getResponse().getStatus();
        return (status >= 200 && status < 300) ? "OK" : "TPESVCFAIL";
    }

    private static Metadata buildMetadata(String targetProject, boolean isCasualReq) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("source", "recorded-proxy");
        meta.put("project", ProjectScope.parse(targetProject).resolveOrDefault(ProjectScope.DEFAULT_RECORDED_PROJECT));
        meta.put("mode", "static");
        meta.put("recordedAt", Instant.now().toString());
        if (isCasualReq) {
            meta.put("protocol", "casual");
        }
        return new Metadata(meta);
    }
}
