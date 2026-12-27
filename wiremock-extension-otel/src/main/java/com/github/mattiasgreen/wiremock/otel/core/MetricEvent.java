package com.github.mattiasgreen.wiremock.otel.core;

import org.jspecify.annotations.Nullable;

/**
 * Pure, sanitized metric observation ready for OpenTelemetry counter and histogram recording.
 */
public record MetricEvent(
        String protocol,
        String trafficType,
        String method,
        int statusCode,
        boolean matched,
        String stubName,
        @Nullable String targetUpstream,
        @Nullable String rpcSystem,
        @Nullable String rpcService,
        @Nullable String rpcStatus,
        double durationMs,
        double upstreamDurationMs) {}
