package com.github.mattiasgreen.wiremock.async.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure, immutable specification for synthesizing a WireMock HTTP request representing
 * an asynchronous message across Kafka, AMQP, IBM MQ, or in-memory channels.
 */
public record SyntheticRequestSpec(
        String protocol,
        String destination,
        String messageId,
        String key,
        String correlationId,
        String replyTo,
        Map<String, String> customHeaders,
        String payload) {

    public static final String HEADER_ASYNC_PROTOCOL = "X-Async-Protocol";
    public static final String HEADER_ASYNC_CHANNEL = "X-Async-Channel";
    public static final String HEADER_ASYNC_MESSAGE_ID = "X-Async-Message-Id";
    public static final String HEADER_ASYNC_KEY = "X-Async-Key";
    public static final String HEADER_ASYNC_CORRELATION_ID = "X-Async-Correlation-Id";
    public static final String HEADER_ASYNC_REPLY_TO = "X-Async-Reply-To";
    public static final String HEADER_LEGACY_PROTOCOL = "X-WireMock-Async-Protocol";
    public static final String HEADER_LEGACY_DESTINATION = "X-Async-Destination";

    public SyntheticRequestSpec {
        protocol = normalizeProtocol(Objects.requireNonNull(protocol, "protocol must not be null"));
        destination = normalizeDestination(Objects.requireNonNull(destination, "destination must not be null"));
        Objects.requireNonNull(messageId, "messageId must not be null");
        Objects.requireNonNull(key, "key must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        Objects.requireNonNull(replyTo, "replyTo must not be null");
        customHeaders = copyNonNullHeaders(Objects.requireNonNull(customHeaders, "customHeaders must not be null"));
        Objects.requireNonNull(payload, "payload must not be null");
    }

    public String url() {
        return "/__async/" + protocol + "/" + destination;
    }

    public String absoluteUrl() {
        return "http://localhost:8080" + url();
    }

    public String contentType() {
        return contentTypeForBody(payload);
    }

    public List<Map.Entry<String, String>> toHeaderEntries() {
        List<Map.Entry<String, String>> headers = new ArrayList<>();
        headers.add(Map.entry("Content-Type", contentType()));
        headers.add(Map.entry(HEADER_ASYNC_PROTOCOL, protocol));
        headers.add(Map.entry(HEADER_ASYNC_CHANNEL, destination));
        headers.add(Map.entry(HEADER_LEGACY_PROTOCOL, protocol));
        headers.add(Map.entry(HEADER_LEGACY_DESTINATION, destination));
        addIfNotBlank(headers, HEADER_ASYNC_MESSAGE_ID, messageId);
        addIfNotBlank(headers, HEADER_ASYNC_KEY, key);
        addIfNotBlank(headers, HEADER_ASYNC_CORRELATION_ID, correlationId);
        addIfNotBlank(headers, HEADER_ASYNC_REPLY_TO, replyTo);
        for (Map.Entry<String, String> entry : customHeaders.entrySet()) {
            headers.add(Map.entry(entry.getKey(), entry.getValue()));
        }
        return Collections.unmodifiableList(headers);
    }

    public static String normalizeProtocol(String rawProtocol) {
        return rawProtocol.isBlank() ? "async" : rawProtocol.toLowerCase(Locale.ROOT);
    }

    public static String normalizeDestination(String rawDestination) {
        return rawDestination.isBlank() ? "unknown" : rawDestination;
    }

    public static String contentTypeForBody(String body) {
        String trimmed = body.trim();
        boolean isJson = trimmed.startsWith("{") || trimmed.startsWith("[");
        return isJson ? "application/json" : "text/plain; charset=UTF-8";
    }

    private static void addIfNotBlank(List<Map.Entry<String, String>> headers, String name, String value) {
        if (!value.isBlank()) {
            headers.add(Map.entry(name, value));
        }
    }

    private static Map<String, String> copyNonNullHeaders(Map<String, String> raw) {
        if (raw.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, String> copy = new LinkedHashMap<>(raw.size());
        for (Map.Entry<String, String> entry : raw.entrySet()) {
            copy.put(entry.getKey(), entry.getValue());
        }
        return Collections.unmodifiableMap(copy);
    }
}
