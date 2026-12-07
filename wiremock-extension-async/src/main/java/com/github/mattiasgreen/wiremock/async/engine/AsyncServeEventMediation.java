package com.github.mattiasgreen.wiremock.async.engine;

import com.github.mattiasgreen.wiremock.async.core.MediationOutcome;
import com.github.mattiasgreen.wiremock.async.core.SyntheticMediationEnvelope;
import com.github.mattiasgreen.wiremock.async.core.SyntheticRequestSpec;
import com.github.mattiasgreen.wiremock.async.model.AsyncMessage;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.common.DataTruncationSettings;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.http.Response;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Humble adapter translating pure {@link SyntheticRequestSpec} and
 * {@link SyntheticMediationEnvelope} values into authentic WireMock {@link ServeEvent}
 * instances for asynchronous Kafka, AMQP, IBM MQ, and bridged queue messages.
 */
public final class AsyncServeEventMediation {

    public static final String HEADER_ASYNC_PROTOCOL = SyntheticRequestSpec.HEADER_ASYNC_PROTOCOL;
    public static final String HEADER_ASYNC_CHANNEL = SyntheticRequestSpec.HEADER_ASYNC_CHANNEL;
    public static final String HEADER_ASYNC_MESSAGE_ID = SyntheticRequestSpec.HEADER_ASYNC_MESSAGE_ID;
    public static final String HEADER_ASYNC_ERROR = SyntheticMediationEnvelope.HEADER_ASYNC_ERROR;
    public static final String HEADER_LEGACY_PROTOCOL = SyntheticRequestSpec.HEADER_LEGACY_PROTOCOL;
    public static final String HEADER_LEGACY_DESTINATION = SyntheticRequestSpec.HEADER_LEGACY_DESTINATION;

    private AsyncServeEventMediation() {}

    public static SyntheticRequestSpec toRequestSpec(AsyncMessage msg, String destinationOverride) {
        Objects.requireNonNull(msg, "msg must not be null");
        String effectiveDest = destinationOverride != null ? destinationOverride : msg.destination();
        return new SyntheticRequestSpec(
                Objects.requireNonNullElse(msg.protocol(), ""),
                Objects.requireNonNullElse(effectiveDest, ""),
                Objects.requireNonNullElse(msg.id(), ""),
                Objects.requireNonNullElse(msg.key(), ""),
                Objects.requireNonNullElse(msg.correlationId(), ""),
                Objects.requireNonNullElse(msg.replyTo(), ""),
                sanitizeHeaders(msg.headers()),
                Objects.requireNonNullElse(msg.payload(), ""));
    }

    public static ImmutableRequest buildSyntheticRequest(AsyncMessage msg) {
        return buildSyntheticRequest(toRequestSpec(msg, null));
    }

    public static ImmutableRequest buildSyntheticRequest(SyntheticRequestSpec spec) {
        Objects.requireNonNull(spec, "spec must not be null");
        HttpHeaders requestHeaders = toHttpHeaders(spec.toHeaderEntries());
        return ImmutableRequest.create()
                .withMethod(RequestMethod.POST)
                .withAbsoluteUrl(spec.absoluteUrl())
                .withHeaders(requestHeaders)
                .withBody(spec.payload().getBytes(StandardCharsets.UTF_8))
                .build();
    }

    public static ServeEvent buildServeEvent(SyntheticMediationEnvelope envelope, StubMapping stubMapping) {
        Objects.requireNonNull(envelope, "envelope must not be null");
        ImmutableRequest syntheticRequest = buildSyntheticRequest(envelope.request());
        HttpHeaders responseHeaders = toHttpHeaders(envelope.toResponseHeaderEntries());
        String responseBody = envelope.responseBody();

        ResponseDefinitionBuilder respDefBuilder = ResponseDefinitionBuilder.responseDefinition()
                .withStatus(envelope.statusCode())
                .withHeaders(responseHeaders);
        envelope.proxiedFrom().ifPresent(respDefBuilder::proxiedFrom);
        if (!responseBody.isBlank()) {
            respDefBuilder.withBody(responseBody);
        }
        ResponseDefinition responseDef = respDefBuilder.build();

        Response response = Response.response()
                .status(envelope.statusCode())
                .headers(responseHeaders)
                .body(responseBody.getBytes(StandardCharsets.UTF_8))
                .build();

        ServeEvent serveEvent = ServeEvent.of(syntheticRequest).withResponseDefinition(responseDef);
        if (stubMapping != null) {
            serveEvent = serveEvent.withStubMapping(stubMapping);
        }

        serveEvent.beforeSend();
        serveEvent.afterSend();
        return serveEvent.complete(response, DataTruncationSettings.DEFAULTS);
    }

    public static ServeEvent fromAsyncMessage(
            AsyncMessage msg, int statusCode, String responseBody, String proxiedFrom, StubMapping stub) {
        return fromAsyncMessage(msg, statusCode, responseBody, proxiedFrom, null, stub);
    }

    public static ServeEvent fromAsyncMessage(
            AsyncMessage msg,
            int statusCode,
            String responseBody,
            String proxiedFrom,
            String asyncError,
            StubMapping stub) {
        if (msg == null) {
            return null;
        }
        SyntheticRequestSpec requestSpec = toRequestSpec(msg, null);
        MediationOutcome outcome = MediationOutcome.of(
                statusCode,
                Objects.requireNonNullElse(responseBody, ""),
                Objects.requireNonNullElse(proxiedFrom, ""),
                Objects.requireNonNullElse(asyncError, ""));
        return buildServeEvent(new SyntheticMediationEnvelope(requestSpec, outcome), stub);
    }

    private static HttpHeaders toHttpHeaders(List<Map.Entry<String, String>> entries) {
        List<HttpHeader> list = new ArrayList<>(entries.size());
        for (Map.Entry<String, String> entry : entries) {
            list.add(new HttpHeader(entry.getKey(), entry.getValue()));
        }
        return new HttpHeaders(list);
    }

    private static Map<String, String> sanitizeHeaders(Map<String, String> rawHeaders) {
        if (rawHeaders == null || rawHeaders.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> cleaned = new LinkedHashMap<>(rawHeaders.size());
        for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                cleaned.put(entry.getKey(), entry.getValue());
            }
        }
        return cleaned;
    }
}
