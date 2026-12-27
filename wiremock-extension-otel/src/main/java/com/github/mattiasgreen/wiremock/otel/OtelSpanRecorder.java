package com.github.mattiasgreen.wiremock.otel;

import com.github.mattiasgreen.wiremock.otel.core.TelemetryRules;
import com.github.mattiasgreen.wiremock.otel.core.TracingState;
import com.github.mattiasgreen.wiremock.otel.tracing.WireMockRequestTextMapGetter;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.trace.OtlpGrpcSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.util.concurrent.TimeUnit;
import org.slf4j.MDC;

/**
 * Package-private helper encapsulating OpenTelemetry SERVER span creation, W3C propagation,
 * semantic attribute population, and MDC correlation for {@link WireMockTelemetryEngine}.
 */
final class OtelSpanRecorder {

    private static final AttributeKey<String> TRACE_HTTP_METHOD = AttributeKey.stringKey("http.request.method");
    private static final AttributeKey<Long> TRACE_HTTP_STATUS = AttributeKey.longKey("http.response.status_code");
    private static final AttributeKey<String> TRACE_URL_PATH = AttributeKey.stringKey("url.path");
    private static final AttributeKey<String> TRACE_URL_QUERY = AttributeKey.stringKey("url.query");
    private static final AttributeKey<String> TRACE_URL_FULL = AttributeKey.stringKey("url.full");
    private static final AttributeKey<String> TRACE_CLIENT_ADDRESS = AttributeKey.stringKey("client.address");
    private static final AttributeKey<Boolean> TRACE_WIREMOCK_MATCHED = AttributeKey.booleanKey("wiremock.matched");
    private static final AttributeKey<String> TRACE_WIREMOCK_STUB_ID = AttributeKey.stringKey("wiremock.stub_id");
    private static final AttributeKey<String> TRACE_WIREMOCK_STUB_NAME = AttributeKey.stringKey("wiremock.stub_name");
    private static final AttributeKey<String> TRACE_WIREMOCK_SCENARIO_NAME =
            AttributeKey.stringKey("wiremock.scenario_name");
    private static final AttributeKey<String> TRACE_WIREMOCK_SCENARIO_STATE =
            AttributeKey.stringKey("wiremock.scenario_state");
    private static final AttributeKey<String> TRACE_WIREMOCK_TRAFFIC_TYPE =
            AttributeKey.stringKey("wiremock.traffic_type");
    private static final AttributeKey<String> TRACE_WIREMOCK_PROTOCOL = AttributeKey.stringKey("wiremock.protocol");
    private static final AttributeKey<String> TRACE_WIREMOCK_TARGET_UPSTREAM =
            AttributeKey.stringKey("wiremock.target_upstream");
    private static final AttributeKey<String> TRACE_RPC_SYSTEM = AttributeKey.stringKey("rpc.system");
    private static final AttributeKey<String> TRACE_RPC_SERVICE = AttributeKey.stringKey("rpc.service");
    private static final AttributeKey<String> TRACE_RPC_METHOD = AttributeKey.stringKey("rpc.method");
    private static final AttributeKey<String> TRACE_CASUAL_ERROR_STATE = AttributeKey.stringKey("casual.error_state");
    private static final AttributeKey<String> TRACE_CASUAL_XID = AttributeKey.stringKey("casual.xid");
    private static final AttributeKey<String> TRACE_CASUAL_XID_GTRID = AttributeKey.stringKey("casual.xid.gtrid");
    private static final AttributeKey<String> TRACE_CASUAL_XID_BQUAL = AttributeKey.stringKey("casual.xid.bqual");
    private static final AttributeKey<Long> TRACE_CASUAL_XID_FORMAT_ID = AttributeKey.longKey("casual.xid.format_id");

    private final OpenTelemetrySdk openTelemetry;
    private final Tracer tracer;

    OtelSpanRecorder(OpenTelemetrySdk openTelemetry, Tracer tracer) {
        this.openTelemetry = openTelemetry;
        this.tracer = tracer;
    }

    static SdkTracerProvider buildTracerProvider(
            TracingState state, Resource resource, SpanExporter customSpanExporter) {
        if (!(state instanceof TracingState.Enabled enabled)) {
            return null;
        }
        SdkTracerProviderBuilder builder =
                SdkTracerProvider.builder().setResource(resource).setSampler(Sampler.alwaysOn());
        if (customSpanExporter != null) {
            builder.addSpanProcessor(SimpleSpanProcessor.create(customSpanExporter));
        } else if (enabled.otlpEndpoint() != null) {
            SpanExporter otlpExporter = OtlpGrpcSpanExporter.builder()
                    .setEndpoint(enabled.otlpEndpoint())
                    .setTimeout(3, TimeUnit.SECONDS)
                    .build();
            builder.addSpanProcessor(BatchSpanProcessor.builder(otlpExporter).build());
        }
        return builder.build();
    }

    Span recordSpan(TrafficClassification tc, ServeEvent serveEvent) {
        Request request = serveEvent.getRequest();
        if (request == null) {
            return null;
        }

        Context extractedContext = openTelemetry
                .getPropagators()
                .getTextMapPropagator()
                .extract(Context.current(), request, WireMockRequestTextMapGetter.INSTANCE);

        String spanName = TelemetryRules.computeSpanName(tc.protocol(), tc.method(), tc.rpcService(), tc.urlPath());
        Span span = tracer.spanBuilder(spanName)
                .setParent(extractedContext)
                .setSpanKind(SpanKind.SERVER)
                .setStartTimestamp(tc.startTimestamp())
                .startSpan();

        try {
            putTraceMdc(span);
            applyHttpAndStubAttributes(span, tc);
            applyRpcAttributes(span, tc, request);
            applyErrorStatus(span, tc);
        } finally {
            span.end(tc.endTimestamp());
            MDC.remove("trace_id");
            MDC.remove("span_id");
        }
        return span;
    }

    private static void putTraceMdc(Span span) {
        String traceId = span.getSpanContext().getTraceId();
        if (traceId != null && !traceId.isBlank()) {
            MDC.put("trace_id", traceId);
        }
        String spanId = span.getSpanContext().getSpanId();
        if (spanId != null && !spanId.isBlank()) {
            MDC.put("span_id", spanId);
        }
    }

    private static void applyHttpAndStubAttributes(Span span, TrafficClassification tc) {
        span.setAttribute(TRACE_HTTP_METHOD, tc.method() != null ? tc.method() : "HTTP");
        span.setAttribute(TRACE_URL_FULL, tc.urlFull());
        span.setAttribute(TRACE_URL_PATH, tc.urlPath());
        putIfNonEmpty(span, TRACE_URL_QUERY, tc.urlQuery());
        putIfNonEmpty(span, TRACE_CLIENT_ADDRESS, tc.clientIp());

        if (tc.statusCode() > 0) {
            span.setAttribute(TRACE_HTTP_STATUS, (long) tc.statusCode());
        }
        span.setAttribute(TRACE_WIREMOCK_MATCHED, tc.matched());
        putIfNonEmpty(span, TRACE_WIREMOCK_STUB_ID, tc.stubId());
        if (tc.stubName() != null && !"none".equals(tc.stubName())) {
            span.setAttribute(TRACE_WIREMOCK_STUB_NAME, tc.stubName());
        }
        putIfNonEmpty(span, TRACE_WIREMOCK_SCENARIO_NAME, tc.scenarioName());
        putIfNonEmpty(span, TRACE_WIREMOCK_SCENARIO_STATE, tc.scenarioState());
        span.setAttribute(TRACE_WIREMOCK_TRAFFIC_TYPE, tc.trafficType());
        putIfNonEmpty(span, TRACE_WIREMOCK_TARGET_UPSTREAM, tc.targetUpstream());
        span.setAttribute(TRACE_WIREMOCK_PROTOCOL, tc.protocol());
    }

    private static void applyRpcAttributes(Span span, TrafficClassification tc, Request request) {
        putIfNonEmpty(span, TRACE_RPC_SYSTEM, tc.rpcSystem());
        putIfNonEmpty(span, TRACE_RPC_SERVICE, tc.rpcService());

        if (!"casual".equals(tc.protocol())) {
            return;
        }
        span.setAttribute(TRACE_RPC_METHOD, "tpcall");
        putIfNonEmpty(span, TRACE_CASUAL_ERROR_STATE, tc.rpcStatus());
        putHeaderAttribute(span, request, "X-Casual-Xid", TRACE_CASUAL_XID);
        putHeaderAttribute(span, request, "X-Casual-Gtrid", TRACE_CASUAL_XID_GTRID);
        putHeaderAttribute(span, request, "X-Casual-Bqual", TRACE_CASUAL_XID_BQUAL);
        putLongHeaderAttribute(span, request, "X-Casual-Format-Id", TRACE_CASUAL_XID_FORMAT_ID);
    }

    private static void applyErrorStatus(Span span, TrafficClassification tc) {
        String errorDescription = TelemetryRules.resolveSpanErrorDescription(
                tc.protocol(), tc.matched(), tc.statusCode(), tc.rpcStatus());
        if (errorDescription != null) {
            span.setStatus(StatusCode.ERROR, errorDescription);
        }
    }

    private static void putIfNonEmpty(Span span, AttributeKey<String> key, String value) {
        if (value != null && !value.isBlank()) {
            span.setAttribute(key, value);
        }
    }

    private static void putHeaderAttribute(Span span, Request request, String headerName, AttributeKey<String> key) {
        HttpHeader header = request.header(headerName);
        if (header != null && header.isPresent()) {
            span.setAttribute(key, header.firstValue());
        }
    }

    private static void putLongHeaderAttribute(Span span, Request request, String headerName, AttributeKey<Long> key) {
        HttpHeader header = request.header(headerName);
        if (header == null || !header.isPresent()) {
            return;
        }
        try {
            span.setAttribute(key, Long.parseLong(header.firstValue()));
        } catch (NumberFormatException ignored) {
            // Ignore malformed numeric header value
        }
    }
}
