package com.github.mattiasgreen.wiremock.otel;

import com.github.mattiasgreen.wiremock.otel.core.OtelTrafficClassifier;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.exporter.prometheus.PrometheusMetricReader;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.prometheus.metrics.expositionformats.PrometheusTextFormatWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class OtelMetricsRegistry {

    private static final OtelMetricsRegistry INSTANCE = new OtelMetricsRegistry();

    public static final AttributeKey<String> ATTR_PROTOCOL = AttributeKey.stringKey("protocol");
    public static final AttributeKey<String> ATTR_TRAFFIC_TYPE = AttributeKey.stringKey("traffic_type");
    public static final AttributeKey<String> ATTR_WIREMOCK_MATCHED = AttributeKey.stringKey("wiremock_matched");
    public static final AttributeKey<String> ATTR_WIREMOCK_STUB_NAME = AttributeKey.stringKey("wiremock_stub_name");
    public static final AttributeKey<String> ATTR_HTTP_METHOD = AttributeKey.stringKey("http_request_method");
    public static final AttributeKey<String> ATTR_HTTP_STATUS = AttributeKey.stringKey("http_response_status_code");
    public static final AttributeKey<String> ATTR_TARGET_UPSTREAM = AttributeKey.stringKey("target_upstream");
    public static final AttributeKey<String> ATTR_RPC_SERVICE = AttributeKey.stringKey("rpc_service");
    public static final AttributeKey<String> ATTR_CASUAL_ERROR_STATE = AttributeKey.stringKey("casual_error_state");

    private final PrometheusMetricReader prometheusReader;
    private final Meter meter;

    private final LongCounter requestsTotal;
    private final DoubleHistogram requestDuration;
    private final DoubleHistogram upstreamDuration;
    private final LongCounter unmatchedTotal;

    public static OtelMetricsRegistry getInstance() {
        return INSTANCE;
    }

    public static OtelMetricsRegistry create() {
        return new OtelMetricsRegistry();
    }

    private OtelMetricsRegistry() {
        this.prometheusReader = new PrometheusMetricReader(false, name -> true);
        SdkMeterProvider meterProvider = SdkMeterProvider.builder()
                .registerMetricReader(prometheusReader)
                .build();

        OpenTelemetrySdk openTelemetry =
                OpenTelemetrySdk.builder().setMeterProvider(meterProvider).build();

        this.meter = openTelemetry.getMeter("wiremock-otel");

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
    }

    public void recordRequest(String method, int statusCode, boolean matched, String stubName, double durationMs) {
        recordRequest(
                "http",
                matched ? "stubbed" : "unmatched",
                method,
                statusCode,
                matched,
                stubName,
                "none",
                null,
                null,
                durationMs,
                0.0);
    }

    public void recordRequest(
            String protocol,
            String trafficType,
            String method,
            int statusCode,
            boolean matched,
            String stubName,
            String targetUpstream,
            String rpcService,
            String rpcStatus,
            double durationMs,
            double upstreamDurationMs) {

        String safeProtocol = OtelTrafficClassifier.nonBlankOrDefault(protocol, "http");
        String safeTrafficType = OtelTrafficClassifier.nonBlankOrDefault(trafficType, "stubbed");

        Attributes attributes = buildRequestAttributes(
                safeProtocol,
                safeTrafficType,
                method,
                statusCode,
                matched,
                stubName,
                targetUpstream,
                rpcService,
                rpcStatus);

        requestsTotal.add(1, attributes);
        requestDuration.record(durationMs, attributes);

        recordUpstreamDurationIfProxied(safeProtocol, safeTrafficType, targetUpstream, statusCode, upstreamDurationMs);
        if (!matched) {
            recordUnmatched(safeProtocol, method, rpcService);
        }
    }

    private static Attributes buildRequestAttributes(
            String safeProtocol,
            String safeTrafficType,
            String method,
            int statusCode,
            boolean matched,
            String stubName,
            String targetUpstream,
            String rpcService,
            String rpcStatus) {
        AttributesBuilder builder = Attributes.builder()
                .put(ATTR_PROTOCOL, safeProtocol)
                .put(ATTR_TRAFFIC_TYPE, safeTrafficType)
                .put(ATTR_WIREMOCK_MATCHED, String.valueOf(matched))
                .put(ATTR_WIREMOCK_STUB_NAME, stubName != null ? stubName : "none");

        appendProtocolAttributes(builder, safeProtocol, method, statusCode, rpcService, rpcStatus);
        appendUpstreamAttribute(builder, safeTrafficType, targetUpstream);
        return builder.build();
    }

    private static void appendProtocolAttributes(
            AttributesBuilder builder,
            String safeProtocol,
            String method,
            int statusCode,
            String rpcService,
            String rpcStatus) {
        if ("casual".equalsIgnoreCase(safeProtocol)) {
            if (rpcService != null && !rpcService.isBlank()) {
                builder.put(ATTR_RPC_SERVICE, rpcService);
            }
            if (rpcStatus != null && !rpcStatus.isBlank()) {
                builder.put(ATTR_CASUAL_ERROR_STATE, rpcStatus);
            }
            return;
        }
        builder.put(ATTR_HTTP_METHOD, method != null ? method : "UNKNOWN");
        builder.put(ATTR_HTTP_STATUS, String.valueOf(statusCode));
    }

    private static void appendUpstreamAttribute(
            AttributesBuilder builder, String safeTrafficType, String targetUpstream) {
        if ("proxied".equalsIgnoreCase(safeTrafficType)
                && targetUpstream != null
                && !targetUpstream.isBlank()
                && !"none".equals(targetUpstream)) {
            builder.put(ATTR_TARGET_UPSTREAM, targetUpstream);
        }
    }

    private void recordUpstreamDurationIfProxied(
            String safeProtocol,
            String safeTrafficType,
            String targetUpstream,
            int statusCode,
            double upstreamDurationMs) {
        if (!"proxied".equalsIgnoreCase(safeTrafficType) || upstreamDurationMs <= 0) {
            return;
        }
        Attributes upstreamAttrs = Attributes.of(
                ATTR_PROTOCOL,
                safeProtocol,
                ATTR_TARGET_UPSTREAM,
                targetUpstream != null ? targetUpstream : "none",
                ATTR_HTTP_STATUS,
                String.valueOf(statusCode));
        upstreamDuration.record(upstreamDurationMs, upstreamAttrs);
    }

    private void recordUnmatched(String safeProtocol, String method, String rpcService) {
        AttributesBuilder unmatchedAttrs = Attributes.builder().put(ATTR_PROTOCOL, safeProtocol);
        if ("casual".equalsIgnoreCase(safeProtocol) && rpcService != null) {
            unmatchedAttrs.put(ATTR_RPC_SERVICE, rpcService);
        } else {
            unmatchedAttrs.put(ATTR_HTTP_METHOD, method != null ? method : "UNKNOWN");
        }
        unmatchedTotal.add(1, unmatchedAttrs.build());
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

    public PrometheusMetricReader getPrometheusReader() {
        return prometheusReader;
    }
}
