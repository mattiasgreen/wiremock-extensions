package com.github.mattiasgreen.wiremock.async.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AsyncCoreAdtTest {

    @Test
    @DisplayName("SyntheticRequestSpec should normalize protocol/destination, detect JSON, and emit canonical headers")
    void syntheticRequestSpecNormalizesAndEmitsHeaders() {
        SyntheticRequestSpec spec = new SyntheticRequestSpec(
                "KAFKA",
                "orders.created",
                "msg-1",
                "key-1",
                "corr-1",
                "orders.reply",
                Map.of("x-tenant", "acme"),
                "{\"orderId\":42}");

        assertThat(spec.protocol()).isEqualTo("kafka");
        assertThat(spec.destination()).isEqualTo("orders.created");
        assertThat(spec.url()).isEqualTo("/__async/kafka/orders.created");
        assertThat(spec.absoluteUrl()).isEqualTo("http://localhost:8080/__async/kafka/orders.created");
        assertThat(spec.contentType()).isEqualTo("application/json");
        assertThat(spec.toHeaderEntries())
                .contains(
                        Map.entry("Content-Type", "application/json"),
                        Map.entry(SyntheticRequestSpec.HEADER_ASYNC_PROTOCOL, "kafka"),
                        Map.entry(SyntheticRequestSpec.HEADER_ASYNC_CHANNEL, "orders.created"),
                        Map.entry(SyntheticRequestSpec.HEADER_LEGACY_PROTOCOL, "kafka"),
                        Map.entry(SyntheticRequestSpec.HEADER_LEGACY_DESTINATION, "orders.created"),
                        Map.entry(SyntheticRequestSpec.HEADER_ASYNC_MESSAGE_ID, "msg-1"),
                        Map.entry(SyntheticRequestSpec.HEADER_ASYNC_KEY, "key-1"),
                        Map.entry(SyntheticRequestSpec.HEADER_ASYNC_CORRELATION_ID, "corr-1"),
                        Map.entry(SyntheticRequestSpec.HEADER_ASYNC_REPLY_TO, "orders.reply"),
                        Map.entry("x-tenant", "acme"));
    }

    @Test
    @DisplayName("SyntheticRequestSpec should apply defaults for blank protocol/destination and omit blank optionals")
    void syntheticRequestSpecAppliesDefaults() {
        SyntheticRequestSpec spec = new SyntheticRequestSpec(" ", "", "", "", "", "", Map.of(), "plain text");

        assertThat(spec.protocol()).isEqualTo("async");
        assertThat(spec.destination()).isEqualTo("unknown");
        assertThat(spec.contentType()).isEqualTo("text/plain; charset=UTF-8");
        List<String> headerNames =
                spec.toHeaderEntries().stream().map(Map.Entry::getKey).toList();
        assertThat(headerNames)
                .doesNotContain(
                        SyntheticRequestSpec.HEADER_ASYNC_MESSAGE_ID,
                        SyntheticRequestSpec.HEADER_ASYNC_KEY,
                        SyntheticRequestSpec.HEADER_ASYNC_CORRELATION_ID,
                        SyntheticRequestSpec.HEADER_ASYNC_REPLY_TO);
    }

    @Test
    @DisplayName("MediationOutcome should enforce sum-type invariants and reject blank required fields")
    void mediationOutcomeEnforcesInvariants() {
        assertThat(MediationOutcome.of(200, "ok", "", "")).isInstanceOf(MediationOutcome.Direct.class);
        assertThat(MediationOutcome.of(200, "{}", "broker/q1", "")).isInstanceOf(MediationOutcome.Bridged.class);
        assertThat(MediationOutcome.of(502, "{}", "broker/q1", "unreachable"))
                .isInstanceOf(MediationOutcome.ProxyError.class);

        assertThatThrownBy(() -> new MediationOutcome.Bridged(200, "ok", "  "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MediationOutcome.ProxyError(502, "{}", "broker/q1", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("SyntheticMediationEnvelope should emit bridged and error headers according to outcome variant")
    void syntheticMediationEnvelopeEmitsOutcomeHeaders() {
        SyntheticRequestSpec req = new SyntheticRequestSpec("amqp", "q.in", "id-9", "", "", "", Map.of(), "hello");

        SyntheticMediationEnvelope direct =
                new SyntheticMediationEnvelope(req, new MediationOutcome.Direct(200, "{\"ok\":true}"));
        assertThat(direct.proxiedFrom()).isEmpty();
        assertThat(direct.asyncError()).isEmpty();
        assertThat(direct.toResponseHeaderEntries())
                .contains(Map.entry("Content-Type", "application/json"))
                .noneMatch(e -> e.getKey().equals(SyntheticMediationEnvelope.HEADER_ASYNC_BRIDGED_TO))
                .noneMatch(e -> e.getKey().equals(SyntheticMediationEnvelope.HEADER_ASYNC_ERROR));

        SyntheticMediationEnvelope bridged =
                new SyntheticMediationEnvelope(req, new MediationOutcome.Bridged(200, "{}", "corp/q.out"));
        assertThat(bridged.proxiedFrom()).contains("corp/q.out");
        assertThat(bridged.asyncError()).isEmpty();
        assertThat(bridged.toResponseHeaderEntries())
                .contains(Map.entry(SyntheticMediationEnvelope.HEADER_ASYNC_BRIDGED_TO, "corp/q.out"));

        SyntheticMediationEnvelope error = new SyntheticMediationEnvelope(
                req, MediationOutcome.ProxyError.badGateway("corp/MISSING", "not found", "{\"error\":true}"));
        assertThat(error.statusCode()).isEqualTo(502);
        assertThat(error.proxiedFrom()).contains("corp/MISSING");
        assertThat(error.asyncError()).contains("not found");
        assertThat(error.toResponseHeaderEntries())
                .contains(
                        Map.entry(SyntheticMediationEnvelope.HEADER_ASYNC_BRIDGED_TO, "corp/MISSING"),
                        Map.entry(SyntheticMediationEnvelope.HEADER_ASYNC_ERROR, "not found"));
    }

    @Test
    @DisplayName("InboundRoutingRules should resolve proxy patterns, correlation headers, and upstream plans")
    void inboundRoutingRulesWorkDeterministically() {
        InboundRoutingRules.CorrelationContext ctx = InboundRoutingRules.extractCorrelationContext(
                Map.of("X-Correlation-Id", "c-123", "replyTo", "resp.queue"));
        assertThat(ctx.correlationId()).isEqualTo("c-123");
        assertThat(ctx.replyTo()).isEqualTo("resp.queue");

        assertThat(InboundRoutingRules.normalizePublishProtocol("")).isEqualTo("in-memory");
        assertThat(InboundRoutingRules.normalizePublishProtocol("ASYNC")).isEqualTo("in-memory");
        assertThat(InboundRoutingRules.normalizePublishProtocol("KAFKA")).isEqualTo("kafka");
        assertThat(InboundRoutingRules.isAsyncUrlPath("/__async/kafka/orders")).isTrue();
        assertThat(InboundRoutingRules.isAsyncUrlPath("/api/orders")).isFalse();

        assertThat(InboundRoutingRules.resolveProxyTargetChannel("orders.eu.in", "orders\\.(.*)\\.in", "", "fwd.$1"))
                .contains("fwd.eu");
        assertThat(InboundRoutingRules.resolveProxyTargetChannel("orders.exact", "", "orders.exact", ""))
                .contains("orders.exact");
        assertThat(InboundRoutingRules.resolveProxyTargetChannel("other", "orders\\..*", "", "fwd"))
                .isEmpty();
        assertThat(InboundRoutingRules.resolveProxyTargetChannel("orders", "", "", ""))
                .isEmpty();

        UpstreamForwardPlan dispatch = InboundRoutingRules.planUpstreamForward("corp-kafka", "orders.out");
        assertThat(dispatch).isInstanceOf(UpstreamForwardPlan.Dispatch.class);
        assertThat(dispatch.proxiedTarget()).isEqualTo("corp-kafka/orders.out");

        UpstreamForwardPlan missing = InboundRoutingRules.planUpstreamForward("", "MISSING_QUEUE");
        assertThat(missing).isInstanceOf(UpstreamForwardPlan.RejectUnreachable.class);
        assertThat(missing.brokerLabel()).isEqualTo("upstream");

        UpstreamForwardPlan unreachable = InboundRoutingRules.planUpstreamForward("unreachable-broker", "q1");
        assertThat(unreachable).isInstanceOf(UpstreamForwardPlan.RejectUnreachable.class);
    }

    @Test
    @DisplayName("TriggerTemplateEvaluator should interpolate response and request jsonPath placeholders")
    void triggerTemplateEvaluatorInterpolatesPlaceholders() {
        Map<String, String> res = Map.of("orderId", "ORD-99", "status", "CREATED");
        Map<String, String> req = Map.of("customer", "alice");

        String out = TriggerTemplateEvaluator.interpolate(
                "order={{jsonPath response.body '$.orderId'}} cust={{jsonPath request.body '$.customer'}} miss={{jsonPath response.body '$.none'}}",
                k -> Optional.ofNullable(res.get(k)),
                k -> Optional.ofNullable(req.get(k)));
        assertThat(out).isEqualTo("order=ORD-99 cust=alice miss=");

        Map<String, String> headers = TriggerTemplateEvaluator.interpolateHeaders(
                Map.of("x-order", "{{jsonPath response.body '$.orderId'}}"),
                k -> Optional.ofNullable(res.get(k)),
                k -> Optional.ofNullable(req.get(k)));
        assertThat(headers).containsEntry("x-order", "ORD-99");

        assertThat(TriggerTemplateEvaluator.interpolate("   ", k -> Optional.empty(), k -> Optional.empty()))
                .isEmpty();
        assertThat(TriggerTemplateEvaluator.replacePlaceholders(
                        "broken {{jsonPath response.body '$.x", "response.body", k -> Optional.of("v")))
                .isEqualTo("broken {{jsonPath response.body '$.x");
    }

    @Test
    @DisplayName("BrokerPoolTransition should decide exact pool lifecycle transitions")
    void brokerPoolTransitionDecidesAllStates() {
        assertThat(BrokerPoolTransition.decide(false, true, true, true))
                .isInstanceOf(BrokerPoolTransition.EvictOnly.class);
        assertThat(BrokerPoolTransition.decide(true, true, true, true))
                .isInstanceOf(BrokerPoolTransition.KeepExisting.class);
        assertThat(BrokerPoolTransition.decide(true, true, false, false))
                .isInstanceOf(BrokerPoolTransition.EvictOnly.class);
        assertThat(BrokerPoolTransition.decide(true, false, false, true))
                .isEqualTo(new BrokerPoolTransition.CreateOrReplace(false));
        assertThat(BrokerPoolTransition.decide(true, true, false, true))
                .isEqualTo(new BrokerPoolTransition.CreateOrReplace(true));
    }

    @Test
    @DisplayName("BrokerConfigRules should build AMQP URIs and mask plaintext secrets while preserving env tokens")
    void brokerConfigRulesBuildsUriAndMasksSecrets() {
        assertThat(BrokerConfigRules.buildAmqpUri("", Map.of())).isEmpty();
        assertThat(BrokerConfigRules.buildAmqpUri("amqps://broker:5671", Map.of()))
                .isEqualTo("amqps://broker:5671");
        assertThat(BrokerConfigRules.buildAmqpUri("broker:5672", Map.of())).isEqualTo("amqp://broker:5672");
        assertThat(BrokerConfigRules.buildAmqpUri("broker:5672", Map.of("username", "u/1", "password", "p@ss")))
                .isEqualTo("amqp://u%2F1:p%40ss@broker:5672");
        assertThat(BrokerConfigRules.buildAmqpUri("broker:5672", Map.of("username", "admin")))
                .isEqualTo("amqp://admin@broker:5672");

        Map<String, String> props = new LinkedHashMap<>();
        props.put("username", "alice");
        props.put("password", "super-secret");
        props.put("sasl.jaas.config", "${KAFKA_JAAS}");
        props.put("apiToken", "tok-123");

        Map<String, String> masked = BrokerConfigRules.maskSensitiveProperties(props);
        assertThat(masked)
                .containsEntry("username", "alice")
                .containsEntry("password", BrokerConfigRules.MASKED_SECRET)
                .containsEntry("sasl.jaas.config", "${KAFKA_JAAS}")
                .containsEntry("apiToken", BrokerConfigRules.MASKED_SECRET);
    }
}
