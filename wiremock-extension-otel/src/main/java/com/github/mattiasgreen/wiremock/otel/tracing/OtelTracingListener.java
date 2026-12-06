package com.github.mattiasgreen.wiremock.otel.tracing;

import com.github.mattiasgreen.wiremock.otel.core.OtelTrafficClassifier;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import java.util.Objects;
import org.slf4j.MDC;

/**
 * ServeEventListener that manages the OpenTelemetry SERVER span lifecycle for every served request.
 * Extracts W3C trace context, applies HTTP semantic attributes, and records errors.
 */
public class OtelTracingListener implements ServeEventListener {

    public static final String LISTENER_NAME = "otel-tracing-listener";

    private static final AttributeKey<String> HTTP_REQUEST_METHOD = AttributeKey.stringKey("http.request.method");
    private static final AttributeKey<Long> HTTP_RESPONSE_STATUS_CODE =
            AttributeKey.longKey("http.response.status_code");
    private static final AttributeKey<String> URL_PATH = AttributeKey.stringKey("url.path");
    private static final AttributeKey<String> URL_QUERY = AttributeKey.stringKey("url.query");
    private static final AttributeKey<String> URL_FULL = AttributeKey.stringKey("url.full");
    private static final AttributeKey<String> CLIENT_ADDRESS = AttributeKey.stringKey("client.address");
    private static final AttributeKey<Boolean> WIREMOCK_MATCHED = AttributeKey.booleanKey("wiremock.matched");
    private static final AttributeKey<String> WIREMOCK_STUB_ID = AttributeKey.stringKey("wiremock.stub_id");
    private static final AttributeKey<String> WIREMOCK_STUB_NAME = AttributeKey.stringKey("wiremock.stub_name");
    private static final AttributeKey<String> WIREMOCK_SCENARIO_NAME = AttributeKey.stringKey("wiremock.scenario_name");
    private static final AttributeKey<String> WIREMOCK_SCENARIO_STATE =
            AttributeKey.stringKey("wiremock.scenario_state");
    private static final AttributeKey<String> WIREMOCK_TRAFFIC_TYPE = AttributeKey.stringKey("wiremock.traffic_type");
    private static final AttributeKey<String> WIREMOCK_PROTOCOL = AttributeKey.stringKey("wiremock.protocol");
    private static final AttributeKey<String> WIREMOCK_TARGET_UPSTREAM =
            AttributeKey.stringKey("wiremock.target_upstream");
    private static final AttributeKey<String> RPC_SYSTEM = AttributeKey.stringKey("rpc.system");
    private static final AttributeKey<String> RPC_SERVICE = AttributeKey.stringKey("rpc.service");
    private static final AttributeKey<String> CASUAL_ERROR_STATE = AttributeKey.stringKey("casual.error_state");

    private final OtelTracingRegistry tracingRegistry;

    public OtelTracingListener() {
        this(OtelTracingRegistry.getInstance());
    }

    public OtelTracingListener(OtelTracingRegistry tracingRegistry) {
        this.tracingRegistry = Objects.requireNonNull(tracingRegistry, "tracingRegistry must not be null");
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
        if (!tracingRegistry.isTracingEnabled() || serveEvent == null || serveEvent.getRequest() == null) {
            return;
        }

        Request request = serveEvent.getRequest();
        Context extractedContext = tracingRegistry
                .getOpenTelemetry()
                .getPropagators()
                .getTextMapPropagator()
                .extract(Context.current(), request, WireMockRequestTextMapGetter.INSTANCE);

        String method = request.getMethod() != null ? request.getMethod().getName() : "HTTP";
        String path = OtelTrafficClassifier.sanitizeSpanPath(request.getUrl());
        Span span = tracingRegistry
                .getTracer()
                .spanBuilder(method + " " + path)
                .setParent(extractedContext)
                .setSpanKind(SpanKind.SERVER)
                .startSpan();

        populateMdc(span);
        applyRequestAttributes(span, request, method, path);
        enrichSpanWithCompletion(span, serveEvent);
        span.end();
    }

    private static void populateMdc(Span span) {
        String traceId = span.getSpanContext().getTraceId();
        if (traceId != null && !traceId.isBlank()) {
            MDC.put("trace_id", traceId);
        }
        String spanId = span.getSpanContext().getSpanId();
        if (spanId != null && !spanId.isBlank()) {
            MDC.put("span_id", spanId);
        }
    }

    private static void applyRequestAttributes(Span span, Request request, String method, String path) {
        span.setAttribute(HTTP_REQUEST_METHOD, method);
        span.setAttribute(URL_FULL, request.getAbsoluteUrl());
        span.setAttribute(URL_PATH, path);

        String query = OtelTrafficClassifier.extractQuery(request.getUrl());
        if (query != null && !query.isEmpty()) {
            span.setAttribute(URL_QUERY, query);
        }
        if (request.getClientIp() != null) {
            span.setAttribute(CLIENT_ADDRESS, request.getClientIp());
        }
    }

    private void enrichSpanWithCompletion(Span span, ServeEvent serveEvent) {
        LoggedResponse response = serveEvent.getResponse();
        boolean matched = serveEvent.getWasMatched();
        StubMapping stub = serveEvent.getStubMapping();

        applyResponseStatus(span, response, matched);
        applyStubAttributes(span, stub);
        applyTrafficAttributes(span, serveEvent, response, stub, matched);
        applyProtocolAttributes(span, serveEvent.getRequest(), response);
    }

    private static void applyResponseStatus(Span span, LoggedResponse response, boolean matched) {
        int statusCode = response != null ? response.getStatus() : 0;
        if (statusCode > 0) {
            span.setAttribute(HTTP_RESPONSE_STATUS_CODE, (long) statusCode);
            if (statusCode >= 500) {
                span.setStatus(StatusCode.ERROR, "HTTP " + statusCode);
            }
        }
        span.setAttribute(WIREMOCK_MATCHED, matched);
        if (!matched && statusCode == 404) {
            span.setStatus(StatusCode.ERROR, "Request unmatched by any WireMock stub");
        }
    }

    private static void applyStubAttributes(Span span, StubMapping stub) {
        if (stub == null) {
            return;
        }
        if (stub.getId() != null) {
            span.setAttribute(WIREMOCK_STUB_ID, stub.getId().toString());
        }
        if (stub.getName() != null) {
            span.setAttribute(WIREMOCK_STUB_NAME, stub.getName());
        }
        if (stub.getScenarioName() != null) {
            span.setAttribute(WIREMOCK_SCENARIO_NAME, stub.getScenarioName());
        }
        if (stub.getRequiredScenarioState() != null) {
            span.setAttribute(WIREMOCK_SCENARIO_STATE, stub.getRequiredScenarioState());
        }
    }

    private static void applyTrafficAttributes(
            Span span, ServeEvent serveEvent, LoggedResponse response, StubMapping stub, boolean matched) {
        ResponseDefinition respDef = serveEvent.getResponseDefinition();
        ResponseDefinition stubResponse = stub != null ? stub.getResponse() : null;

        boolean isFault =
                (respDef != null && respDef.getFault() != null) || (response != null && response.getFault() != null);
        boolean isProxied = (respDef != null && respDef.isProxyResponse())
                || (stubResponse != null && stubResponse.isProxyResponse());
        String targetUpstream = OtelTrafficClassifier.firstNonBlank(
                respDef != null ? respDef.getProxyBaseUrl() : null,
                stubResponse != null ? stubResponse.getProxyBaseUrl() : null,
                null);

        span.setAttribute(WIREMOCK_TRAFFIC_TYPE, OtelTrafficClassifier.resolveTrafficType(isFault, isProxied, matched));
        if (targetUpstream != null) {
            span.setAttribute(WIREMOCK_TARGET_UPSTREAM, targetUpstream);
        }
    }

    private static void applyProtocolAttributes(Span span, Request request, LoggedResponse response) {
        String protocol = resolveProtocol(request);
        span.setAttribute(WIREMOCK_PROTOCOL, protocol);
        if ("casual".equals(protocol) && request != null) {
            applyCasualRpcAttributes(span, request, response);
        }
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

    private static void applyCasualRpcAttributes(Span span, Request request, LoggedResponse response) {
        span.setAttribute(RPC_SYSTEM, "casual");
        String rpcService = OtelTrafficClassifier.resolveCasualRpcService(
                firstHeaderValue(request, "X-Casual-Service"), request.getUrl());
        if (rpcService != null) {
            span.setAttribute(RPC_SERVICE, rpcService);
        }
        if (response != null && response.getHeaders() != null) {
            HttpHeader errorState = response.getHeaders().getHeader("X-Casual-Error-State");
            if (errorState.isPresent()) {
                span.setAttribute(CASUAL_ERROR_STATE, errorState.firstValue());
            }
        }
    }

    private static String firstHeaderValue(Request request, String name) {
        HttpHeader header = request.header(name);
        return header.isPresent() ? header.firstValue() : null;
    }
}
