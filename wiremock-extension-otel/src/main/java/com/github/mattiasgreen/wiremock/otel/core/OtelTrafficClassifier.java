package com.github.mattiasgreen.wiremock.otel.core;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Pure classification and URL parsing helpers for OpenTelemetry metrics and spans.
 */
public final class OtelTrafficClassifier {

    private static final String CASUAL_SERVICES_PREFIX = "/__casual/services/";

    private OtelTrafficClassifier() {}

    public static String resolveProtocol(
            @Nullable String explicitProtocol,
            boolean hasCasualServiceHeader,
            @Nullable String url,
            @Nullable String contentType,
            boolean hasGrpcServiceHeader) {
        if (explicitProtocol != null && !explicitProtocol.isBlank()) {
            return explicitProtocol.toLowerCase(Locale.ROOT);
        }
        if (hasCasualServiceHeader || (url != null && url.startsWith("/__casual/"))) {
            return "casual";
        }
        if (hasGrpcServiceHeader || (contentType != null && contentType.contains("application/grpc"))) {
            return "grpc";
        }
        return "http";
    }

    public static @Nullable String resolveCasualRpcService(@Nullable String casualServiceHeader, @Nullable String url) {
        if (casualServiceHeader != null) {
            return casualServiceHeader;
        }
        if (url == null || !url.startsWith(CASUAL_SERVICES_PREFIX)) {
            return null;
        }
        String remainder = url.substring(CASUAL_SERVICES_PREFIX.length());
        int end = findDelimiterIndex(remainder);
        return remainder.substring(0, end);
    }

    private static int findDelimiterIndex(String text) {
        int end = text.length();
        int slashIdx = text.indexOf('/');
        if (slashIdx >= 0) {
            end = Math.min(end, slashIdx);
        }
        int queryIdx = text.indexOf('?');
        if (queryIdx >= 0) {
            end = Math.min(end, queryIdx);
        }
        return end;
    }

    public static String resolveTrafficType(boolean isFault, boolean isProxied, boolean matched) {
        if (isFault) {
            return "fault";
        }
        if (isProxied) {
            return "proxied";
        }
        return matched ? "stubbed" : "unmatched";
    }

    public static String firstNonBlank(@Nullable String primary, @Nullable String fallback, String defaultValue) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback;
        }
        return defaultValue;
    }

    public static String nonBlankOrDefault(@Nullable String value, String defaultValue) {
        return value != null && !value.isBlank() ? value : defaultValue;
    }

    public static String sanitizeSpanPath(@Nullable String rawUrl) {
        if (rawUrl == null || rawUrl.isEmpty()) {
            return "/";
        }
        int queryIndex = rawUrl.indexOf('?');
        return queryIndex >= 0 ? rawUrl.substring(0, queryIndex) : rawUrl;
    }

    public static @Nullable String extractQuery(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return null;
        }
        int queryIndex = rawUrl.indexOf('?');
        return (queryIndex >= 0 && queryIndex + 1 < rawUrl.length()) ? rawUrl.substring(queryIndex + 1) : null;
    }
}
