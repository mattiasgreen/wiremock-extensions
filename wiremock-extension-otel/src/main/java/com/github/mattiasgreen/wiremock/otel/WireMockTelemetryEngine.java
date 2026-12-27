package com.github.mattiasgreen.wiremock.otel;

import com.github.mattiasgreen.wiremock.otel.core.MetricEvent;
import com.github.mattiasgreen.wiremock.otel.core.TelemetryRules;
import com.github.mattiasgreen.wiremock.otel.core.TracingState;
import com.github.mattiasgreen.wiremock.support.NetEmProxyMetricsSnapshot;
import com.github.tomakehurst.wiremock.core.Admin;
import com.github.tomakehurst.wiremock.extension.WireMockServices;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.exporter.prometheus.PrometheusMetricReader;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.OpenTelemetrySdkBuilder;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Deep, instance-scoped telemetry engine combining OpenTelemetry metrics, distributed tracing,
 * W3C context propagation, asynchronous runtime/NetEm gauges, and Prometheus exposition.
 */
public class WireMockTelemetryEngine implements Closeable, AutoCloseable {

    public static final String INSTRUMENTATION_NAME = "wiremock-otel";

    // Standard Semantic Metric Attribute Keys
    public static final AttributeKey<String> ATTR_PROTOCOL = AttributeKey.stringKey("protocol");
    public static final AttributeKey<String> ATTR_TRAFFIC_TYPE = AttributeKey.stringKey("traffic_type");
    public static final AttributeKey<String> ATTR_WIREMOCK_MATCHED = AttributeKey.stringKey("wiremock_matched");
    public static final AttributeKey<String> ATTR_WIREMOCK_STUB_NAME = AttributeKey.stringKey("wiremock_stub_name");
    public static final AttributeKey<String> ATTR_HTTP_METHOD = AttributeKey.stringKey("http_request_method");
    public static final AttributeKey<String> ATTR_HTTP_STATUS = AttributeKey.stringKey("http_response_status_code");
    public static final AttributeKey<String> ATTR_TARGET_UPSTREAM = AttributeKey.stringKey("target_upstream");
    public static final AttributeKey<String> ATTR_RPC_SYSTEM = AttributeKey.stringKey("rpc_system");
    public static final AttributeKey<String> ATTR_RPC_SERVICE = AttributeKey.stringKey("rpc_service");
    public static final AttributeKey<String> ATTR_CASUAL_ERROR_STATE = AttributeKey.stringKey("casual_error_state");

    private static final WireMockTelemetryEngine GLOBAL_INSTANCE = new WireMockTelemetryEngine();

    private final OpenTelemetrySdk openTelemetry;
    private final SdkMeterProvider meterProvider;
    private final SdkTracerProvider tracerProvider;
    private final PrometheusMetricReader prometheusReader;
    private final Meter meter;
    private final Tracer tracer;
    private final TracingState tracingState;
    private final OtelSpanRecorder spanRecorder;

    private final LongCounter requestsTotal;
    private final DoubleHistogram requestDuration;
    private final DoubleHistogram upstreamDuration;
    private final LongCounter unmatchedTotal;

    private final Set<String> seenStubNames = ConcurrentHashMap.newKeySet();
    private final Set<String> seenRpcServices = ConcurrentHashMap.newKeySet();
    private final Set<String> seenUpstreams = ConcurrentHashMap.newKeySet();

    private final Supplier<Admin> adminSupplier;
    private volatile Admin admin;

    public static WireMockTelemetryEngine getInstance() {
        return GLOBAL_INSTANCE;
    }

    public static WireMockTelemetryEngine create() {
        return new WireMockTelemetryEngine();
    }

    public static WireMockTelemetryEngine create(WireMockServices services) {
        Supplier<Admin> adminSupplier = services != null ? services::getAdmin : null;
        Supplier<Collection<NetEmProxyMetricsSnapshot>> netEmSupplier =
                OtelNetEmMetricsBinder.serviceNetEmSupplier(services);
        return new WireMockTelemetryEngine(
                resolveTracingEnabled(), resolveOtlpEndpoint(), null, adminSupplier, netEmSupplier);
    }

    public static WireMockTelemetryEngine create(
            boolean tracingEnabled,
            String otlpEndpoint,
            SpanExporter customSpanExporter,
            Supplier<Admin> adminSupplier) {
        return new WireMockTelemetryEngine(
                tracingEnabled,
                otlpEndpoint,
                customSpanExporter,
                adminSupplier,
                OtelNetEmMetricsBinder.defaultNetEmSupplier());
    }

    private WireMockTelemetryEngine() {
        this(resolveTracingEnabled(), resolveOtlpEndpoint(), null, null, OtelNetEmMetricsBinder.defaultNetEmSupplier());
    }

    public WireMockTelemetryEngine(
            boolean tracingEnabled,
            String otlpEndpoint,
            SpanExporter customSpanExporter,
            Supplier<Admin> adminSupplier,
            Supplier<Collection<NetEmProxyMetricsSnapshot>> netEmSupplier) {

        this.tracingState = TracingState.of(tracingEnabled, otlpEndpoint);
        this.adminSupplier = adminSupplier;

        Resource resource = buildResource();
        this.prometheusReader = new PrometheusMetricReader(false, name -> false);
        this.meterProvider = SdkMeterProvider.builder()
                .setResource(resource)
                .registerMetricReader(prometheusReader)
                .build();

        this.tracerProvider = OtelSpanRecorder.buildTracerProvider(this.tracingState, resource, customSpanExporter);
        this.openTelemetry = buildOpenTelemetrySdk(meterProvider, tracerProvider);
        this.meter = openTelemetry.getMeter(INSTRUMENTATION_NAME);
        this.tracer = openTelemetry.getTracer(INSTRUMENTATION_NAME);
        this.spanRecorder = this.tracingState.isEnabled() ? new OtelSpanRecorder(openTelemetry, tracer) : null;

        this.requestsTotal = meter.counterBuilder("wiremock_requests_total")
                .setDescription("Total requests handled by WireMock")
                .build();
        this.requestDuration = meter.histogramBuilder("wiremock_request_duration_ms")
                .setDescription("WireMock request execution duration in milliseconds")
                .setUnit("ms")
                .build();
        this.upstreamDuration = meter.histogramBuilder("wiremock_upstream_duration_ms")
                .setDescription("Upstream target execution duration in milliseconds for proxied requests")
                .setUnit("ms")
                .build();
        this.unmatchedTotal = meter.counterBuilder("wiremock_requests_unmatched_total")
                .setDescription("Total requests that did not match any stub")
                .build();

        OtelNetEmMetricsBinder.registerRuntimeGauges(meter, this::getAdmin);
        OtelNetEmMetricsBinder.registerNetEmInstruments(meter, netEmSupplier);
    }

    public void setAdmin(Admin admin) {
        if (admin != null) {
            this.admin = admin;
        }
    }

    public void recordMetrics(TrafficClassification tc) {
        if (tc == null) {
            return;
        }
        MetricEvent event = toBoundedMetricEvent(tc);
        Attributes attributes = buildRequestAttributes(event);
        requestsTotal.add(1, attributes);
        requestDuration.record(event.durationMs(), attributes);
        recordUpstreamMetric(event);
        recordUnmatchedMetric(event);
    }

    public Span recordSpan(TrafficClassification tc, ServeEvent serveEvent) {
        if (spanRecorder == null || tc == null || serveEvent == null) {
            return null;
        }
        return spanRecorder.recordSpan(tc, serveEvent);
    }

    public String scrapePrometheusText() {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        PrometheusTextFormatWriter writer = new PrometheusTextFormatWriter(false);
        try {
            writer.write(baos, prometheusReader.collect());
            return baos.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new RuntimeException("Failed to format Prometheus metrics", e);
        }
    }

    public OpenTelemetrySdk getOpenTelemetry() {
        return openTelemetry;
    }

    public PrometheusMetricReader getPrometheusReader() {
        return prometheusReader;
    }

    public Tracer getTracer() {
        return tracer;
    }

    public Meter getMeter() {
        return meter;
    }

    public boolean isTracingEnabled() {
        return tracingState.isEnabled();
    }

    public TracingState getTracingState() {
        return tracingState;
    }

    @Override
    public void close() {
        if (tracerProvider != null) {
            tracerProvider.close();
        }
        if (meterProvider != null) {
            meterProvider.close();
        }
        openTelemetry.close();
    }

    private Admin getAdmin() {
        if (adminSupplier != null) {
            Admin resolved = adminSupplier.get();
            if (resolved != null) {
                return resolved;
            }
        }
        return admin;
    }

    private MetricEvent toBoundedMetricEvent(TrafficClassification tc) {
        String protocol = TelemetryRules.normalizeProtocol(tc.protocol());
        String trafficType = TelemetryRules.sanitizeLabel(tc.trafficType(), "stubbed");
        String method = TelemetryRules.sanitizeLabel(tc.method(), "UNKNOWN");
        String stubName =
                boundLabel(TelemetryRules.sanitizeLabel(tc.stubName(), TelemetryRules.NONE_LABEL), seenStubNames);
        String rawUpstream = TelemetryRules.normalizeUpstream(tc.targetUpstream());
        String upstream = rawUpstream != null ? boundLabel(rawUpstream, seenUpstreams) : null;
        String rpcSystem = tc.rpcSystem() != null && !tc.rpcSystem().isBlank()
                ? TelemetryRules.normalizeProtocol(tc.rpcSystem())
                : null;
        String rpcService = tc.rpcService() != null && !tc.rpcService().isBlank()
                ? boundLabel(
                        TelemetryRules.sanitizeLabel(tc.rpcService(), TelemetryRules.UNKNOWN_LABEL), seenRpcServices)
                : null;
        String rpcStatus = tc.rpcStatus() != null && !tc.rpcStatus().isBlank()
                ? TelemetryRules.sanitizeLabel(tc.rpcStatus(), "OK")
                : null;
        return new MetricEvent(
                protocol,
                trafficType,
                method,
                tc.statusCode(),
                tc.matched(),
                stubName,
                upstream,
                rpcSystem,
                rpcService,
                rpcStatus,
                tc.durationMs(),
                tc.upstreamDurationMs());
    }

    private static String boundLabel(String sanitized, Set<String> seen) {
        boolean alreadySeen = seen.contains(sanitized);
        String resolved = TelemetryRules.resolveBoundedLabel(
                sanitized, seen.size(), alreadySeen, TelemetryRules.DEFAULT_MAX_CARDINALITY);
        if (!alreadySeen && !TelemetryRules.OVERFLOW_LABEL.equals(resolved)) {
            seen.add(resolved);
        }
        return resolved;
    }

    private static Attributes buildRequestAttributes(MetricEvent event) {
        AttributesBuilder builder = Attributes.builder()
                .put(ATTR_PROTOCOL, event.protocol())
                .put(ATTR_TRAFFIC_TYPE, event.trafficType())
                .put(ATTR_WIREMOCK_MATCHED, String.valueOf(event.matched()))
                .put(ATTR_WIREMOCK_STUB_NAME, event.stubName());

        if (event.rpcSystem() != null) {
            builder.put(ATTR_RPC_SYSTEM, event.rpcSystem());
        }
        if (event.rpcService() != null) {
            builder.put(ATTR_RPC_SERVICE, event.rpcService());
        }
        if ("casual".equals(event.protocol())) {
            if (event.rpcStatus() != null) {
                builder.put(ATTR_CASUAL_ERROR_STATE, event.rpcStatus());
            }
        } else {
            builder.put(ATTR_HTTP_METHOD, event.method());
            builder.put(ATTR_HTTP_STATUS, String.valueOf(event.statusCode()));
        }
        if ("proxied".equalsIgnoreCase(event.trafficType()) && event.targetUpstream() != null) {
            builder.put(ATTR_TARGET_UPSTREAM, event.targetUpstream());
        }
        return builder.build();
    }

    private void recordUpstreamMetric(MetricEvent event) {
        if (!"proxied".equalsIgnoreCase(event.trafficType()) || event.upstreamDurationMs() <= 0) {
            return;
        }
        Attributes upstreamAttrs = Attributes.of(
                ATTR_PROTOCOL,
                event.protocol(),
                ATTR_TARGET_UPSTREAM,
                event.targetUpstream() != null ? event.targetUpstream() : TelemetryRules.NONE_LABEL,
                ATTR_HTTP_STATUS,
                String.valueOf(event.statusCode()));
        upstreamDuration.record(event.upstreamDurationMs(), upstreamAttrs);
    }

    private void recordUnmatchedMetric(MetricEvent event) {
        if (event.matched()) {
            return;
        }
        AttributesBuilder attrs = Attributes.builder().put(ATTR_PROTOCOL, event.protocol());
        if ("casual".equals(event.protocol()) && event.rpcService() != null) {
            attrs.put(ATTR_RPC_SERVICE, event.rpcService());
        } else {
            attrs.put(ATTR_HTTP_METHOD, event.method());
        }
        unmatchedTotal.add(1, attrs.build());
    }

    private static Resource buildResource() {
        return Resource.getDefault()
                .merge(Resource.create(Attributes.builder()
                        .put("service.name", resolveServiceName())
                        .put("service.namespace", "wiremock")
                        .build()));
    }

    private static OpenTelemetrySdk buildOpenTelemetrySdk(
            SdkMeterProvider meterProvider, SdkTracerProvider tracerProvider) {
        OpenTelemetrySdkBuilder sdkBuilder = OpenTelemetrySdk.builder()
                .setMeterProvider(meterProvider)
                .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()));
        if (tracerProvider != null) {
            sdkBuilder.setTracerProvider(tracerProvider);
        }
        return sdkBuilder.build();
    }

    private static boolean resolveTracingEnabled() {
        String prop = System.getProperty("wiremock.otel.tracing.enabled");
        if (prop != null) {
            return Boolean.parseBoolean(prop);
        }
        String env = System.getenv("WIREMOCK_OTEL_TRACING_ENABLED");
        return env == null || Boolean.parseBoolean(env);
    }

    private static String resolveOtlpEndpoint() {
        String resolved = firstNonBlank(
                System.getProperty("wiremock.otel.exporter.otlp.endpoint"),
                System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT"));
        return resolved != null ? resolved : System.getenv("WIREMOCK_OTEL_EXPORTER_OTLP_ENDPOINT");
    }

    private static String resolveServiceName() {
        String resolved =
                firstNonBlank(System.getProperty("wiremock.otel.service.name"), System.getenv("OTEL_SERVICE_NAME"));
        return resolved != null ? resolved : "wiremock";
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return (second != null && !second.isBlank()) ? second : null;
    }
}
