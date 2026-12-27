package com.github.mattiasgreen.wiremock.otel;

import com.github.mattiasgreen.wiremock.otel.core.TelemetryRules;
import com.github.mattiasgreen.wiremock.support.ServeEventTrafficSupport;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.time.Instant;
import java.util.Date;

/**
 * Immutable domain representation of classified traffic derived from a WireMock {@link ServeEvent}.
 * Centralizes protocol sniffing, proxy target resolution, RPC service extraction, and timings.
 */
public record TrafficClassification(
        String protocol,
        String trafficType,
        String method,
        int statusCode,
        boolean matched,
        String stubId,
        String stubName,
        String scenarioName,
        String scenarioState,
        String targetUpstream,
        String rpcSystem,
        String rpcService,
        String rpcStatus,
        String urlPath,
        String urlQuery,
        String urlFull,
        String clientIp,
        double durationMs,
        double upstreamDurationMs,
        Instant startTimestamp,
        Instant endTimestamp) {

    public static TrafficClassification from(ServeEvent serveEvent) {
        if (serveEvent == null) {
            return emptyDefault();
        }

        LoggedRequest request = serveEvent.getRequest();
        LoggedResponse response = serveEvent.getResponse();
        RequestInfo reqInfo = extractRequestInfo(request);
        StubInfo stubInfo = extractStubInfo(serveEvent.getStubMapping());
        int statusCode = response != null ? response.getStatus() : 0;

        String protocol = ServeEventTrafficSupport.detectProtocol(request);
        RpcInfo rpcInfo = extractRpcInfo(protocol, request, response, statusCode);

        boolean isProxied = ServeEventTrafficSupport.isProxied(serveEvent);
        String targetUpstream = ServeEventTrafficSupport.extractTargetUpstream(serveEvent);
        String trafficType = ServeEventTrafficSupport.classifyTrafficType(serveEvent);
        TimingInfo timing = extractTimingInfo(serveEvent, request, isProxied);

        return new TrafficClassification(
                protocol,
                trafficType,
                reqInfo.method(),
                statusCode,
                serveEvent.getWasMatched(),
                stubInfo.stubId(),
                stubInfo.stubName(),
                stubInfo.scenarioName(),
                stubInfo.scenarioState(),
                targetUpstream,
                rpcInfo.rpcSystem(),
                rpcInfo.rpcService(),
                rpcInfo.rpcStatus(),
                reqInfo.urlPath(),
                reqInfo.urlQuery(),
                reqInfo.urlFull(),
                ServeEventTrafficSupport.extractClientIpOrRaw(request),
                timing.durationMs(),
                timing.upstreamDurationMs(),
                timing.start(),
                timing.end());
    }

    private static TrafficClassification emptyDefault() {
        Instant now = Instant.now();
        return new TrafficClassification(
                "http",
                "unmatched",
                "UNKNOWN",
                0,
                false,
                null,
                "none",
                null,
                null,
                null,
                null,
                null,
                null,
                "/",
                null,
                "/",
                null,
                0.0,
                0.0,
                now,
                now);
    }

    private static RequestInfo extractRequestInfo(LoggedRequest request) {
        if (request == null) {
            return new RequestInfo("UNKNOWN", "/", "/", null);
        }
        String method = request.getMethod() != null ? request.getMethod().getName() : "UNKNOWN";
        String urlFull = request.getAbsoluteUrl() != null ? request.getAbsoluteUrl() : "/";
        String rawUrl = request.getUrl();
        return new RequestInfo(
                method, urlFull, TelemetryRules.sanitizeSpanPath(rawUrl), TelemetryRules.extractQuery(rawUrl));
    }

    private static StubInfo extractStubInfo(StubMapping stubMapping) {
        if (stubMapping == null) {
            return new StubInfo(null, "none", null, null);
        }
        String stubId = stubMapping.getId() != null ? stubMapping.getId().toString() : null;
        String stubName = stubMapping.getName() != null ? stubMapping.getName() : "none";
        return new StubInfo(stubId, stubName, stubMapping.getScenarioName(), stubMapping.getRequiredScenarioState());
    }

    private static RpcInfo extractRpcInfo(
            String protocol, LoggedRequest request, LoggedResponse response, int statusCode) {
        if (request == null) {
            return new RpcInfo(null, null, null);
        }
        if ("casual".equals(protocol)) {
            String service =
                    TelemetryRules.extractCasualService(headerValue(request, "X-Casual-Service"), request.getUrl());
            String errorHeader = responseHeaderValue(response, "X-Casual-Error-State");
            String status = TelemetryRules.resolveRpcStatus(protocol, errorHeader, false, statusCode);
            return new RpcInfo("casual", service, status);
        }
        if (TelemetryRules.isAsyncProtocol(protocol)) {
            String service = TelemetryRules.extractAsyncService(
                    headerValue(request, "X-Async-Channel"),
                    headerValue(request, "X-Async-Destination"),
                    request.getUrl());
            boolean hasAsyncError = responseHeaderValue(response, "X-Async-Error") != null;
            String status = TelemetryRules.resolveRpcStatus(protocol, null, hasAsyncError, statusCode);
            return new RpcInfo(protocol, service, status);
        }
        return new RpcInfo(null, null, null);
    }

    private static TimingInfo extractTimingInfo(ServeEvent serveEvent, LoggedRequest request, boolean isProxied) {
        double durationMs = 0.0;
        double upstreamDurationMs = 0.0;
        if (serveEvent.getTiming() != null) {
            if (serveEvent.getTiming().getTotalTime() != null) {
                durationMs = serveEvent.getTiming().getTotalTime();
            }
            if (isProxied) {
                Integer serveTime = serveEvent.getTiming().getServeTime();
                upstreamDurationMs = serveTime != null ? serveTime.doubleValue() : durationMs;
            }
        }
        Date loggedDate = request != null ? request.getLoggedDate() : null;
        Instant start = loggedDate != null ? loggedDate.toInstant() : Instant.now();
        long durationNanos = Math.max(0L, (long) (durationMs * 1_000_000.0));
        return new TimingInfo(durationMs, upstreamDurationMs, start, start.plusNanos(durationNanos));
    }

    private static String headerValue(LoggedRequest request, String name) {
        HttpHeader header = request.header(name);
        return (header != null && header.isPresent()) ? header.firstValue() : null;
    }

    private static String responseHeaderValue(LoggedResponse response, String name) {
        if (response == null || response.getHeaders() == null) {
            return null;
        }
        HttpHeader header = response.getHeaders().getHeader(name);
        return (header != null && header.isPresent()) ? header.firstValue() : null;
    }

    private record RequestInfo(String method, String urlFull, String urlPath, String urlQuery) {}

    private record StubInfo(String stubId, String stubName, String scenarioName, String scenarioState) {}

    private record RpcInfo(String rpcSystem, String rpcService, String rpcStatus) {}

    private record TimingInfo(double durationMs, double upstreamDurationMs, Instant start, Instant end) {}
}
