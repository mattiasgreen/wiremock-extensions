package com.github.mattiasgreen.wiremock.support;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Immutable point-in-time snapshot of traffic counters for a single TCP NetEm proxy.
 *
 * @param name configured proxy name (defaults to {@code ""} if {@code null})
 * @param activeConnections current number of open TCP connections (clamped to {@code >= 0})
 * @param normalTransfers cumulative count of unimpaired transfers (clamped to {@code >= 0})
 * @param impairedTransfers cumulative count of impaired transfers (clamped to {@code >= 0})
 * @param toxicCounters immutable per-toxic impairment counters (values clamped to {@code >= 0})
 * @param bytesUpstreamNormal cumulative upstream bytes for unimpaired transfers (clamped to {@code >= 0})
 * @param bytesDownstreamNormal cumulative downstream bytes for unimpaired transfers (clamped to {@code >= 0})
 * @param bytesUpstreamImpaired cumulative upstream bytes for impaired transfers (clamped to {@code >= 0})
 * @param bytesDownstreamImpaired cumulative downstream bytes for impaired transfers (clamped to {@code >= 0})
 */
public record NetEmProxyMetricsSnapshot(
        String name,
        long activeConnections,
        long normalTransfers,
        long impairedTransfers,
        Map<String, Long> toxicCounters,
        long bytesUpstreamNormal,
        long bytesDownstreamNormal,
        long bytesUpstreamImpaired,
        long bytesDownstreamImpaired) {

    public NetEmProxyMetricsSnapshot {
        name = name != null ? name : "";
        activeConnections = Math.max(0L, activeConnections);
        normalTransfers = Math.max(0L, normalTransfers);
        impairedTransfers = Math.max(0L, impairedTransfers);
        toxicCounters = sanitizeCounters(toxicCounters);
        bytesUpstreamNormal = Math.max(0L, bytesUpstreamNormal);
        bytesDownstreamNormal = Math.max(0L, bytesDownstreamNormal);
        bytesUpstreamImpaired = Math.max(0L, bytesUpstreamImpaired);
        bytesDownstreamImpaired = Math.max(0L, bytesDownstreamImpaired);
    }

    private static Map<String, Long> sanitizeCounters(Map<String, Long> rawCounters) {
        if (rawCounters == null || rawCounters.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> sanitized = new LinkedHashMap<>();
        for (Map.Entry<String, Long> entry : rawCounters.entrySet()) {
            if (entry.getKey() != null) {
                long value = entry.getValue() != null ? Math.max(0L, entry.getValue()) : 0L;
                sanitized.put(entry.getKey(), value);
            }
        }
        return Map.copyOf(sanitized);
    }
}
