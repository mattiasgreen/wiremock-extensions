package com.github.mattiasgreen.wiremock.otel.core;

import java.util.Locale;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Pure classification, label sanitization, cardinality bounding, and span naming rules for
 * OpenTelemetry metrics and traces.
 */
public final class TelemetryRules {

    public static final int MAX_LABEL_LENGTH = 128;
    public static final int DEFAULT_MAX_CARDINALITY = 256;
    public static final String OVERFLOW_LABEL = "__other__";
    public static final String UNKNOWN_LABEL = "unknown";
    public static final String NONE_LABEL = "none";

    private static final String CASUAL_SERVICES_PREFIX = "/__casual/services/";
    private static final String ASYNC_PREFIX = "/__async/";

    private static final Set<String> ALLOWED_PROTOCOLS = Set.of(
            "http",
            "https",
            "grpc",
            "casual",
            "kafka",
            "amqp",
            "ibmmq",
            "in-memory",
            "async",
            "graphql",
            "soap",
            "websocket");

    private static final Set<String> ASYNC_PROTOCOLS = Set.of("kafka", "amqp", "ibmmq", "in-memory", "async");

    private TelemetryRules() {}

    /**
     * Strips line breaks, trims whitespace, and caps length to {@value #MAX_LABEL_LENGTH} characters.
     */
    public static String sanitizeLabel(@Nullable String value, String defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String trimmed = value.trim();
        StringBuilder sb = new StringBuilder(Math.min(trimmed.length(), MAX_LABEL_LENGTH));
        for (int i = 0; i < trimmed.length() && sb.length() < MAX_LABEL_LENGTH; i++) {
            char c = trimmed.charAt(i);
            if (!isLineBreak(c)) {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? defaultValue : cleaned;
    }

    /**
     * Normalizes a protocol label against the canonical allowlist to prevent unbounded cardinality.
     */
    public static String normalizeProtocol(@Nullable String protocol) {
        if (protocol == null || protocol.isBlank()) {
            return "http";
        }
        String normalized = sanitizeLabel(protocol, "http").toLowerCase(Locale.ROOT);
        return ALLOWED_PROTOCOLS.contains(normalized) ? normalized : "other";
    }

    /**
     * Normalizes a proxy upstream target to {@code scheme://authority} (stripping path/query) and
     * caps length. Returns {@code null} when absent or {@code "none"}.
     */
    public static @Nullable String normalizeUpstream(@Nullable String upstream) {
        if (upstream == null || upstream.isBlank()) {
            return null;
        }
        String cleaned = sanitizeLabel(upstream, NONE_LABEL);
        if (NONE_LABEL.equalsIgnoreCase(cleaned)) {
            return null;
        }
        int schemeIdx = cleaned.indexOf("://");
        if (schemeIdx >= 0) {
            int pathStart = cleaned.indexOf('/', schemeIdx + 3);
            if (pathStart >= 0) {
                cleaned = cleaned.substring(0, pathStart);
            }
        }
        int queryStart = cleaned.indexOf('?');
        if (queryStart >= 0) {
            cleaned = cleaned.substring(0, queryStart);
        }
        return cleaned.isEmpty() ? null : cleaned;
    }

    /**
     * Pure cardinality-bounding decision: retains {@code sanitized} when already tracked or under
     * {@code maxCardinality}, otherwise collapses into {@value #OVERFLOW_LABEL}.
     */
    public static String resolveBoundedLabel(
            String sanitized, int currentDistinctCount, boolean alreadySeen, int maxCardinality) {
        if (alreadySeen || currentDistinctCount < maxCardinality) {
            return sanitized;
        }
        return OVERFLOW_LABEL;
    }

    /** Returns {@code true} if the protocol represents an async broker/queue transport. */
    public static boolean isAsyncProtocol(@Nullable String protocol) {
        return protocol != null && ASYNC_PROTOCOLS.contains(protocol.toLowerCase(Locale.ROOT));
    }

    /** Extracts the path component of a raw URL, defaulting to {@code "/"}. */
    public static String sanitizeSpanPath(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return "/";
        }
        int queryIndex = rawUrl.indexOf('?');
        return queryIndex >= 0 ? rawUrl.substring(0, queryIndex) : rawUrl;
    }

    /** Extracts the query string after {@code '?'}, or {@code null} when absent/empty. */
    public static @Nullable String extractQuery(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        int queryIndex = rawUrl.indexOf('?');
        return (queryIndex >= 0 && queryIndex + 1 < rawUrl.length()) ? rawUrl.substring(queryIndex + 1) : null;
    }

    /** Extracts a Casual RPC service name from header or synthetic {@code /__casual/services/} URL. */
    public static @Nullable String extractCasualService(@Nullable String headerValue, @Nullable String rawUrl) {
        if (headerValue != null && !headerValue.isBlank()) {
            return headerValue;
        }
        if (rawUrl == null || !rawUrl.startsWith(CASUAL_SERVICES_PREFIX)) {
            return null;
        }
        String remainder = rawUrl.substring(CASUAL_SERVICES_PREFIX.length());
        int end = firstDelimiterIndex(remainder, '/', '?');
        return remainder.substring(0, end);
    }

    /** Extracts an async channel/destination from headers or synthetic {@code /__async/} URL. */
    public static @Nullable String extractAsyncService(
            @Nullable String channelHeader, @Nullable String destinationHeader, @Nullable String rawUrl) {
        if (channelHeader != null && !channelHeader.isBlank()) {
            return channelHeader;
        }
        if (destinationHeader != null && !destinationHeader.isBlank()) {
            return destinationHeader;
        }
        if (rawUrl == null || !rawUrl.startsWith(ASYNC_PREFIX)) {
            return null;
        }
        String sub = rawUrl.substring(ASYNC_PREFIX.length());
        int slashIdx = sub.indexOf('/');
        if (slashIdx >= 0 && slashIdx < sub.length() - 1) {
            String dest = sub.substring(slashIdx + 1);
            return dest.substring(0, firstDelimiterIndex(dest, '?', '?'));
        }
        return sub;
    }

    /** Resolves the RPC status string for Casual or async protocols, or {@code null} for plain HTTP. */
    public static @Nullable String resolveRpcStatus(
            String protocol, @Nullable String casualErrorHeader, boolean hasAsyncErrorHeader, int statusCode) {
        if ("casual".equals(protocol)) {
            return (casualErrorHeader != null && !casualErrorHeader.isBlank()) ? casualErrorHeader : "OK";
        }
        if (isAsyncProtocol(protocol)) {
            return (hasAsyncErrorHeader || statusCode >= 500) ? "ERROR" : "OK";
        }
        return null;
    }

    /** Computes the canonical OpenTelemetry SERVER span name. */
    public static String computeSpanName(
            @Nullable String protocol, @Nullable String method, @Nullable String rpcService, String urlPath) {
        if ("casual".equals(protocol)) {
            return "casual." + (rpcService != null && !rpcService.isBlank() ? rpcService : UNKNOWN_LABEL);
        }
        String safeMethod = (method != null && !method.isBlank()) ? method : "HTTP";
        return safeMethod + " " + urlPath;
    }

    /**
     * Resolves the OpenTelemetry error status description for a span, or {@code null} when status
     * should remain {@code UNSET}.
     */
    public static @Nullable String resolveSpanErrorDescription(
            @Nullable String protocol, boolean matched, int statusCode, @Nullable String rpcStatus) {
        if ("casual".equals(protocol) && rpcStatus != null && !"OK".equalsIgnoreCase(rpcStatus)) {
            return "Casual error: " + rpcStatus;
        }
        if (statusCode >= 500) {
            return "HTTP " + statusCode;
        }
        if (!matched && statusCode == 404) {
            return "Request unmatched by any WireMock stub";
        }
        return null;
    }

    private static int firstDelimiterIndex(String text, char first, char second) {
        int end = text.length();
        int idx1 = text.indexOf(first);
        if (idx1 >= 0) {
            end = Math.min(end, idx1);
        }
        int idx2 = text.indexOf(second);
        if (idx2 >= 0) {
            end = Math.min(end, idx2);
        }
        return end;
    }

    private static boolean isLineBreak(char c) {
        return c == '\r' || c == '\n' || c == '\u2028' || c == '\u2029';
    }
}
