package com.github.mattiasgreen.wiremock.ui;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.github.mattiasgreen.wiremock.ui.core.JournalFilterCriteria;
import com.github.mattiasgreen.wiremock.ui.core.JournalVerdict;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.admin.Router;
import com.github.tomakehurst.wiremock.admin.model.SingleServedStubResult;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.AdminApiExtension;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.http.QueryParameter;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class UiAdminApiEndpoint implements AdminApiExtension {

    public static final String EXTENSION_NAME = "ui-admin-endpoint";

    private static final String JSON_UTF8 = "application/json; charset=utf-8";
    private static final String NO_CACHE = "no-cache, no-store, must-revalidate";

    private static final List<String> EXTENSION_MODULES = List.of(
            "wiremock-extension-ui",
            "wiremock-extension-common",
            "wiremock-extension-tcp-netem",
            "wiremock-extension-otel",
            "wiremock-extension-openapi",
            "wiremock-extension-json-logging",
            "wiremock-extension-casual",
            "wiremock-extension-async",
            "wiremock-extension-journal",
            "wiremock-extension-bundle");

    private static final Pattern COMMIT_PATTERN = Pattern.compile("\"commit\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile("\"buildTimestamp\"\\s*:\\s*\"([^\"]+)\"");

    private final JournalFilterService journalFilterService;

    public UiAdminApiEndpoint() {
        this(new JournalFilterService());
    }

    public UiAdminApiEndpoint(JournalFilterService journalFilterService) {
        this.journalFilterService =
                Objects.requireNonNull(journalFilterService, "journalFilterService must not be null");
    }

    @Override
    public String getName() {
        return EXTENSION_NAME;
    }

    @Override
    public void contributeAdminApiRoutes(Router router) {
        router.add(RequestMethod.GET, "/ui", (admin, serveEvent, pathParams) -> serveResource("/ui/index.html"));
        router.add(RequestMethod.GET, "/ui/", (admin, serveEvent, pathParams) -> serveResource("/ui/index.html"));
        router.add(
                RequestMethod.GET,
                "/ui/index.html",
                (admin, serveEvent, pathParams) -> serveResource("/ui/index.html"));
        router.add(RequestMethod.GET, "/ui/version", (admin, serveEvent, pathParams) -> serveVersionInfo());
        router.add(
                RequestMethod.GET,
                "/ui/api/requests",
                (admin, serveEvent, pathParams) -> serveJournalRequests(admin, serveEvent));
        router.add(
                RequestMethod.GET,
                "/ui/api/requests/{id}",
                (admin, serveEvent, pathParams) -> serveJournalRequestDetail(admin, pathParams.get("id")));
        router.add(
                RequestMethod.GET,
                "/ui/{file}",
                (admin, serveEvent, pathParams) -> serveResource("/ui/" + pathParams.get("file")));
        router.add(
                RequestMethod.GET,
                "/ui/modules/{module}",
                (admin, serveEvent, pathParams) -> serveResource("/ui/modules/" + pathParams.get("module")));
        router.add(
                RequestMethod.GET,
                "/ui/modules/core/{module}",
                (admin, serveEvent, pathParams) -> serveResource("/ui/modules/core/" + pathParams.get("module")));
    }

    private ResponseDefinition serveJournalRequests(Admin admin, ServeEvent serveEvent) {
        Request request = serveEvent.getRequest();
        JournalFilterCriteria criteria = parseFilterCriteria(request);
        boolean summaryOnly = Boolean.parseBoolean(firstQueryParam(request, "summary"));

        List<ServeEvent> allEvents = admin.getServeEvents().getServeEvents();
        JournalFilterService.EnrichedJournalFilterResult result =
                journalFilterService.filterEnriched(allEvents, criteria);

        List<Object> enrichedRequests = projectJournalViews(result, summaryOnly);
        Map<String, Object> respMap = Map.of(
                "requests",
                enrichedRequests,
                "meta",
                Map.of(
                        "total",
                        result.total(),
                        "filtered",
                        result.filtered(),
                        "limit",
                        criteria.limit(),
                        "summary",
                        summaryOnly),
                "requestJournalDisabled",
                false);
        return noCacheJsonOk(respMap);
    }

    private static JournalFilterCriteria parseFilterCriteria(Request request) {
        String query = firstQueryParam(request, "q");
        boolean unmatchedOnly = Boolean.parseBoolean(firstQueryParam(request, "unmatched"));
        JournalVerdict verdict = JournalVerdict.resolveFilter(firstQueryParam(request, "verdict"), unmatchedOnly)
                .orElse(null);
        Integer status = JournalFilterCriteria.parseOptionalInt(firstQueryParam(request, "status"))
                .orElse(null);
        var since = JournalFilterCriteria.parseInstant(firstQueryParam(request, "since"))
                .orElse(null);
        var until = JournalFilterCriteria.parseInstant(firstQueryParam(request, "until"))
                .orElse(null);
        int limit = JournalFilterCriteria.parseLimit(firstQueryParam(request, "limit"));
        return JournalFilterCriteria.of(query, verdict, status, since, until, limit);
    }

    private static String firstQueryParam(Request request, String name) {
        QueryParameter param = request.queryParameter(name);
        return (param != null && param.isPresent()) ? param.firstValue() : "";
    }

    private static List<Object> projectJournalViews(
            JournalFilterService.EnrichedJournalFilterResult result, boolean summaryOnly) {
        List<Object> views = new ArrayList<>(result.requests().size());
        for (ServeEvent ev : result.requests()) {
            String srcIp = ClientSourceResolver.extractSourceIp(ev.getRequest());
            String srcHost = srcIp.isEmpty() ? "" : result.resolvedHosts().getOrDefault(srcIp, "");
            views.add(summaryOnly ? toSummaryMap(ev, srcIp, srcHost) : new EnrichedServeEventView(ev, srcIp, srcHost));
        }
        return views;
    }

    private ResponseDefinition serveJournalRequestDetail(Admin admin, String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return jsonError(400, "{\"error\":\"Missing request id\"}");
        }
        Optional<UUID> uuid = parseUuid(rawId);
        if (uuid.isEmpty()) {
            return jsonError(400, "{\"error\":\"Invalid request UUID\"}");
        }

        SingleServedStubResult result = admin.getServedStub(uuid.get());
        if (result == null || !result.isPresent() || result.getItem() == null) {
            return jsonError(404, "{\"error\":\"Request not found\"}");
        }

        ServeEvent ev = result.getItem();
        String srcIp = ClientSourceResolver.extractSourceIp(ev.getRequest());
        String srcHost = journalFilterService.resolveSourceHost(srcIp);
        return noCacheJsonOk(new EnrichedServeEventView(ev, srcIp, srcHost));
    }

    private static Optional<UUID> parseUuid(String rawId) {
        try {
            return Optional.of(UUID.fromString(rawId.trim()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    static Map<String, Object> toSummaryMap(ServeEvent ev, String srcIp, String srcHost) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", ev.getId() != null ? ev.getId().toString() : null);
        map.put("wasMatched", ev.getWasMatched());
        map.put("summaryOnly", true);
        map.put("sourceIp", srcIp != null ? srcIp : "");
        map.put("sourceHost", srcHost != null ? srcHost : "");
        if (ev.getTiming() != null) {
            map.put("timing", ev.getTiming());
        }
        putIfPresent(map, "request", buildRequestSummary(ev.getRequest()));
        putIfPresent(map, "response", buildResponseSummary(ev.getResponse()));
        putIfPresent(map, "responseDefinition", buildResponseDefinitionSummary(ev.getResponseDefinition()));
        putIfPresent(map, "stubMapping", buildStubMappingSummary(ev.getStubMapping()));
        return map;
    }

    private static void putIfPresent(Map<String, Object> target, String key, Map<String, Object> value) {
        if (value != null) {
            target.put(key, value);
        }
    }

    private static Map<String, Object> buildRequestSummary(LoggedRequest req) {
        if (req == null) {
            return null;
        }
        Map<String, Object> reqMap = new LinkedHashMap<>();
        reqMap.put("url", req.getUrl());
        reqMap.put("absoluteUrl", req.getAbsoluteUrl());
        reqMap.put("method", req.getMethod() != null ? req.getMethod().getName() : null);
        reqMap.put("clientIp", req.getClientIp());
        reqMap.put("headers", toHeaderMap(req.getHeaders()));
        if (req.getLoggedDate() != null) {
            reqMap.put("loggedDate", req.getLoggedDate().getTime());
        }
        reqMap.put("loggedDateString", req.getLoggedDateString());
        return reqMap;
    }

    private static Map<String, Object> buildResponseSummary(LoggedResponse res) {
        if (res == null) {
            return null;
        }
        Map<String, Object> resMap = new LinkedHashMap<>();
        resMap.put("status", res.getStatus());
        resMap.put("headers", toHeaderMap(res.getHeaders()));
        return resMap;
    }

    private static Map<String, Object> buildResponseDefinitionSummary(ResponseDefinition rd) {
        if (rd == null) {
            return null;
        }
        Map<String, Object> rdMap = new LinkedHashMap<>();
        rdMap.put("status", rd.getStatus());
        rdMap.put("headers", toHeaderMap(rd.getHeaders()));
        if (rd.getProxyBaseUrl() != null) {
            rdMap.put("proxyBaseUrl", rd.getProxyBaseUrl());
        }
        if (rd.getTransformers() != null && !rd.getTransformers().isEmpty()) {
            rdMap.put("transformers", rd.getTransformers());
        }
        return rdMap;
    }

    private static Map<String, Object> buildStubMappingSummary(StubMapping stub) {
        if (stub == null) {
            return null;
        }
        Map<String, Object> stubMap = new LinkedHashMap<>();
        stubMap.put("id", stub.getId() != null ? stub.getId().toString() : null);
        stubMap.put("name", stub.getName());
        if (stub.getPriority() != null) {
            stubMap.put("priority", stub.getPriority());
        }
        if (stub.getMetadata() != null) {
            stubMap.put("metadata", stub.getMetadata());
        }
        Map<String, Object> stubRespMap = buildStubResponseSummary(stub.getResponse());
        if (!stubRespMap.isEmpty()) {
            stubMap.put("response", stubRespMap);
        }
        return stubMap;
    }

    private static Map<String, Object> buildStubResponseSummary(ResponseDefinition stubResp) {
        if (stubResp == null) {
            return Map.of();
        }
        Map<String, Object> stubRespMap = new LinkedHashMap<>();
        if (stubResp.getProxyBaseUrl() != null) {
            stubRespMap.put("proxyBaseUrl", stubResp.getProxyBaseUrl());
        }
        List<String> transformers = stubResp.getTransformers();
        if (transformers != null && !transformers.isEmpty()) {
            stubRespMap.put("transformers", transformers);
        }
        if (isTemplatedResponse(stubResp, transformers)) {
            stubRespMap.put("isTemplated", true);
        }
        return stubRespMap;
    }

    private static boolean isTemplatedResponse(ResponseDefinition stubResp, List<String> transformers) {
        return (transformers != null && transformers.contains("response-template"))
                || (stubResp.getBody() != null && stubResp.getBody().contains("{{"));
    }

    private static Map<String, Object> toHeaderMap(HttpHeaders headers) {
        if (headers == null || headers.size() == 0) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (HttpHeader header : headers.all()) {
            if (header != null && header.key() != null) {
                out.put(header.key(), header.isSingleValued() ? header.firstValue() : header.values());
            }
        }
        return out;
    }

    private ResponseDefinition serveVersionInfo() {
        Map<String, Map<String, String>> extensions = loadExtensionBuildInfos();
        Map<String, String> selfInfo =
                extensions.getOrDefault("wiremock-extension-ui", readBuildInfo("/ui/build-info.json"));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("commit", selfInfo.getOrDefault("commit", "unknown"));
        payload.put("buildTimestamp", selfInfo.getOrDefault("buildTimestamp", ""));
        String wiremockVersion = WireMockServer.class.getPackage().getImplementationVersion();
        if (wiremockVersion != null && !wiremockVersion.isBlank()) {
            payload.put("wiremockVersion", wiremockVersion);
        }
        payload.put("extensions", extensions);
        return noCacheJsonOk(payload);
    }

    private Map<String, Map<String, String>> loadExtensionBuildInfos() {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String module : EXTENSION_MODULES) {
            Map<String, String> info = readBuildInfo("/META-INF/wiremock-extensions/" + module + ".json");
            if (!info.isEmpty()) {
                result.put(module, info);
            }
        }
        return result;
    }

    private Map<String, String> readBuildInfo(String resourcePath) {
        try (InputStream is = UiAdminApiEndpoint.class.getResourceAsStream(resourcePath)) {
            if (is == null) {
                return Map.of();
            }
            String raw = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> info = new LinkedHashMap<>();
            Matcher commitMatcher = COMMIT_PATTERN.matcher(raw);
            if (commitMatcher.find()) {
                info.put("commit", commitMatcher.group(1));
            }
            Matcher tsMatcher = TIMESTAMP_PATTERN.matcher(raw);
            if (tsMatcher.find()) {
                info.put("buildTimestamp", tsMatcher.group(1));
            }
            return info;
        } catch (IOException ignored) {
            return Map.of();
        }
    }

    private ResponseDefinition serveResource(String resourcePath) {
        UiAssetLoader.StaticAsset asset = UiAssetLoader.loadStaticAsset(resourcePath);
        if (!asset.found()) {
            return ResponseDefinitionBuilder.responseDefinition()
                    .withStatus(404)
                    .withHeader("Content-Type", "text/plain; charset=utf-8")
                    .withHeader("Cache-Control", "no-cache")
                    .withBody("Asset not found")
                    .build();
        }
        ResponseDefinitionBuilder builder = ResponseDefinitionBuilder.responseDefinition()
                .withStatus(200)
                .withHeader("Content-Type", asset.mimeType())
                .withHeader("Cache-Control", NO_CACHE)
                .withHeader("X-Content-Type-Options", "nosniff")
                .withHeader("Referrer-Policy", "no-referrer")
                .withBody(asset.content());
        if (asset.mimeType().startsWith("text/html")) {
            builder.withHeader(
                    "Content-Security-Policy",
                    "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self' http: https:");
        }
        return builder.build();
    }

    private static ResponseDefinition noCacheJsonOk(Object payload) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(200)
                .withHeader("Content-Type", JSON_UTF8)
                .withHeader("Cache-Control", NO_CACHE)
                .withBody(Json.write(payload))
                .build();
    }

    private static ResponseDefinition jsonError(int status, String jsonBody) {
        return ResponseDefinitionBuilder.responseDefinition()
                .withStatus(status)
                .withHeader("Content-Type", JSON_UTF8)
                .withBody(jsonBody)
                .build();
    }

    static final class EnrichedServeEventView {

        private final ServeEvent event;
        private final String sourceIp;
        private final String sourceHost;

        EnrichedServeEventView(ServeEvent event, String sourceIp, String sourceHost) {
            this.event = event;
            this.sourceIp = sourceIp;
            this.sourceHost = sourceHost;
        }

        @JsonUnwrapped
        public ServeEvent getEvent() {
            return event;
        }

        public String getSourceIp() {
            return sourceIp;
        }

        public String getSourceHost() {
            return sourceHost;
        }
    }
}
