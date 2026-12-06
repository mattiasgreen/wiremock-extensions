package com.github.mattiasgreen.wiremock.otel;

import com.github.mattiasgreen.wiremock.otel.core.OtelTrafficClassifier;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.Objects;

public class OtelMetricsListener implements ServeEventListener {

    public static final String LISTENER_NAME = "otel-metrics-listener";

    private final OtelMetricsRegistry metricsRegistry;

    public OtelMetricsListener() {
        this(OtelMetricsRegistry.getInstance());
    }

    public OtelMetricsListener(OtelMetricsRegistry metricsRegistry) {
        this.metricsRegistry = Objects.requireNonNull(metricsRegistry, "metricsRegistry must not be null");
    }

    @Override
    public String getName() {
        return LISTENER_NAME;
    }

    @Override
    public boolean applyGlobally() {
        return true;
    }

    @Override
    public void afterComplete(ServeEvent serveEvent, Parameters parameters) {
        if (serveEvent == null) {
            return;
        }

        Request request = serveEvent.getRequest();
        LoggedResponse response = serveEvent.getResponse();
        ResponseDefinition respDef = serveEvent.getResponseDefinition();
        StubMapping stubMapping = serveEvent.getStubMapping();
        boolean matched = serveEvent.getWasMatched();

        String protocol = resolveProtocol(request);
        boolean isCasual = "casual".equals(protocol) && request != null;
        String rpcService = isCasual ? resolveCasualRpcService(request) : null;
        String rpcStatus = isCasual ? resolveCasualErrorState(response) : null;

        boolean isFault = isFault(respDef, response);
        boolean isProxied = isProxied(respDef, stubMapping);
        String trafficType = OtelTrafficClassifier.resolveTrafficType(isFault, isProxied, matched);
        double durationMs = resolveDurationMs(serveEvent);
        double upstreamDurationMs = resolveUpstreamDurationMs(serveEvent, isProxied, durationMs);

        metricsRegistry.recordRequest(
                protocol,
                trafficType,
                extractMethod(request),
                response != null ? response.getStatus() : 0,
                matched,
                extractStubName(stubMapping),
                resolveTargetUpstream(respDef, stubMapping),
                rpcService,
                rpcStatus,
                durationMs,
                upstreamDurationMs);
    }

    private static String extractMethod(Request request) {
        return request != null && request.getMethod() != null
                ? request.getMethod().getName()
                : "UNKNOWN";
    }

    private static String extractStubName(StubMapping stubMapping) {
        return stubMapping != null && stubMapping.getName() != null ? stubMapping.getName() : "none";
    }

    private static String resolveProtocol(Request request) {
        if (request == null) {
            return "http";
        }
        return OtelTrafficClassifier.resolveProtocol(
                firstHeaderValue(request, "X-WireMock-Protocol"),
                request.header("X-Casual-Service").isPresent(),
                request.getUrl(),
                firstHeaderValue(request, "Content-Type"),
                request.header("X-Grpc-Service").isPresent());
    }

    private static String resolveCasualRpcService(Request request) {
        return OtelTrafficClassifier.resolveCasualRpcService(
                firstHeaderValue(request, "X-Casual-Service"), request.getUrl());
    }

    private static String resolveCasualErrorState(LoggedResponse response) {
        if (response == null || response.getHeaders() == null) {
            return "OK";
        }
        HttpHeader header = response.getHeaders().getHeader("X-Casual-Error-State");
        return header.isPresent() ? header.firstValue() : "OK";
    }

    private static String firstHeaderValue(Request request, String name) {
        HttpHeader header = request.header(name);
        return header.isPresent() ? header.firstValue() : null;
    }

    private static boolean isFault(ResponseDefinition respDef, LoggedResponse response) {
        return (respDef != null && respDef.getFault() != null) || (response != null && response.getFault() != null);
    }

    private static boolean isProxied(ResponseDefinition respDef, StubMapping stubMapping) {
        ResponseDefinition stubResponse = stubMapping != null ? stubMapping.getResponse() : null;
        return (respDef != null && respDef.isProxyResponse())
                || (stubResponse != null && stubResponse.isProxyResponse());
    }

    private static String resolveTargetUpstream(ResponseDefinition respDef, StubMapping stubMapping) {
        ResponseDefinition stubResponse = stubMapping != null ? stubMapping.getResponse() : null;
        return OtelTrafficClassifier.firstNonBlank(
                respDef != null ? respDef.getProxyBaseUrl() : null,
                stubResponse != null ? stubResponse.getProxyBaseUrl() : null,
                "none");
    }

    private static double resolveDurationMs(ServeEvent serveEvent) {
        if (serveEvent.getTiming() == null || serveEvent.getTiming().getTotalTime() == null) {
            return 0.0;
        }
        return serveEvent.getTiming().getTotalTime();
    }

    private static double resolveUpstreamDurationMs(ServeEvent serveEvent, boolean isProxied, double durationMs) {
        if (!isProxied || serveEvent.getTiming() == null) {
            return 0.0;
        }
        Integer serveTime = serveEvent.getTiming().getServeTime();
        return serveTime != null ? serveTime.doubleValue() : durationMs;
    }
}
