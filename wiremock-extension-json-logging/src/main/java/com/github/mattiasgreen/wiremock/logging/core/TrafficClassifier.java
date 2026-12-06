package com.github.mattiasgreen.wiremock.logging.core;

import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Pure classification helpers for structured WireMock traffic log events.
 */
public final class TrafficClassifier {

    private TrafficClassifier() {}

    public static String resolveTrafficType(boolean isFault, boolean isProxied, boolean matched) {
        if (isFault) {
            return "fault";
        }
        if (isProxied) {
            return "proxied";
        }
        return matched ? "stubbed" : "unmatched";
    }

    public static String resolveProtocol(
            String explicitProtocol,
            boolean hasCasualServiceHeader,
            String url,
            String contentType,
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

    public static @Nullable String firstNonBlank(@Nullable String primary, @Nullable String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary;
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback;
        }
        return null;
    }
}
