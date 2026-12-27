package com.github.mattiasgreen.wiremock.otel.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.mattiasgreen.wiremock.otel.TrafficClassification;
import com.github.mattiasgreen.wiremock.otel.WireMockTelemetryEngine;
import com.github.mattiasgreen.wiremock.otel.tracing.OtelTracingListener;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TelemetryRulesTest {

    @Test
    void shouldNormalizeProtocolAgainstCanonicalAllowlist() {
        assertThat(TelemetryRules.normalizeProtocol("HTTP")).isEqualTo("http");
        assertThat(TelemetryRules.normalizeProtocol("casual")).isEqualTo("casual");
        assertThat(TelemetryRules.normalizeProtocol("kafka")).isEqualTo("kafka");
        assertThat(TelemetryRules.normalizeProtocol("in-memory")).isEqualTo("in-memory");
        assertThat(TelemetryRules.normalizeProtocol(null)).isEqualTo("http");
        assertThat(TelemetryRules.normalizeProtocol("   ")).isEqualTo("http");
        assertThat(TelemetryRules.normalizeProtocol("custom-attacker-proto-12345"))
                .isEqualTo("other");
    }

    @Test
    void shouldNormalizeUpstreamStrippingPathAndQuery() {
        assertThat(TelemetryRules.normalizeUpstream("http://localhost:8080/api/v1/orders/999?token=abc"))
                .isEqualTo("http://localhost:8080");
        assertThat(TelemetryRules.normalizeUpstream("https://upstream.internal:8443"))
                .isEqualTo("https://upstream.internal:8443");
        assertThat(TelemetryRules.normalizeUpstream("none")).isNull();
        assertThat(TelemetryRules.normalizeUpstream("   ")).isNull();
        assertThat(TelemetryRules.normalizeUpstream(null)).isNull();
    }

    @Test
    void shouldSanitizeLabelAndCapLength() {
        assertThat(TelemetryRules.sanitizeLabel("order\r\nservice\u2028name\u2029", "default"))
                .isEqualTo("orderservicename");

        String oversized = "s".repeat(TelemetryRules.MAX_LABEL_LENGTH + 50);
        assertThat(TelemetryRules.sanitizeLabel(oversized, "default")).hasSize(TelemetryRules.MAX_LABEL_LENGTH);
        assertThat(TelemetryRules.sanitizeLabel("   ", "fallback")).isEqualTo("fallback");
    }

    @Test
    void shouldBoundLabelCardinalityWithOverflowBucket() {
        assertThat(TelemetryRules.resolveBoundedLabel("svc-1", 10, false, 256)).isEqualTo("svc-1");
        assertThat(TelemetryRules.resolveBoundedLabel("svc-1", 256, true, 256)).isEqualTo("svc-1");
        assertThat(TelemetryRules.resolveBoundedLabel("svc-257", 256, false, 256))
                .isEqualTo(TelemetryRules.OVERFLOW_LABEL);
    }

    @Test
    void shouldExtractCasualAndAsyncServicesAndSpanNames() {
        assertThat(TelemetryRules.extractCasualService(null, "/__casual/services/order_svc/extra?x=1"))
                .isEqualTo("order_svc");
        assertThat(TelemetryRules.extractAsyncService(null, null, "/__async/kafka/orders.events?p=1"))
                .isEqualTo("orders.events");
        assertThat(TelemetryRules.computeSpanName("casual", "POST", "order_svc", "/__casual/services/order_svc"))
                .isEqualTo("casual.order_svc");
        assertThat(TelemetryRules.computeSpanName("http", "GET", null, "/api/v1/items"))
                .isEqualTo("GET /api/v1/items");
        assertThat(TelemetryRules.resolveSpanErrorDescription("http", false, 404, null))
                .isEqualTo("Request unmatched by any WireMock stub");
        assertThat(TelemetryRules.resolveSpanErrorDescription("casual", true, 200, "TPESVCERR"))
                .isEqualTo("Casual error: TPESVCERR");
        assertThat(TelemetryRules.resolveSpanErrorDescription("http", true, 200, null))
                .isNull();
    }

    @Test
    void shouldShortCircuitTracingWhenDisabledWithoutAllocatingSpans() {
        try (InMemorySpanExporter exporter = InMemorySpanExporter.create();
                WireMockTelemetryEngine engine = WireMockTelemetryEngine.create(false, null, exporter, null)) {

            assertThat(engine.isTracingEnabled()).isFalse();
            assertThat(engine.getTracingState()).isInstanceOf(TracingState.Disabled.class);

            OtelTracingListener listener = new OtelTracingListener(engine);
            // Subclass throws if any method on ServeEvent is accessed, proving OtelTracingListener
            // short-circuits on !engine.isTracingEnabled() BEFORE calling TrafficClassification.from(serveEvent).
            ServeEvent poisoningEvent = new ServeEvent(null, null, null, null, null, false, null, null) {
                @Override
                public com.github.tomakehurst.wiremock.verification.LoggedRequest getRequest() {
                    throw new AssertionError("ServeEvent must not be inspected when tracing is disabled");
                }
            };
            listener.afterComplete(poisoningEvent, Parameters.empty());

            assertThat(exporter.getFinishedSpanItems()).isEmpty();
        }
    }

    @Test
    void shouldCollapseOverflowStubNamesInTelemetryEngineMetrics() {
        try (WireMockTelemetryEngine engine = WireMockTelemetryEngine.create(false, null, null, null)) {
            Instant now = Instant.now();
            for (int i = 0; i < TelemetryRules.DEFAULT_MAX_CARDINALITY + 5; i++) {
                TrafficClassification tc = new TrafficClassification(
                        "http",
                        "stubbed",
                        "GET",
                        200,
                        true,
                        "id-" + i,
                        "stub-" + i,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        "/items/" + i,
                        null,
                        "http://localhost/items/" + i,
                        null,
                        1.0,
                        0.0,
                        now,
                        now);
                engine.recordMetrics(tc);
            }

            String scraped = engine.scrapePrometheusText();
            assertThat(scraped).contains("wiremock_stub_name=\"" + TelemetryRules.OVERFLOW_LABEL + "\"");
        }
    }
}
