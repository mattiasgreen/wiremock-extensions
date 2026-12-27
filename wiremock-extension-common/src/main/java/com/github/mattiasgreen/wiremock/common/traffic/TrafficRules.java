package com.github.mattiasgreen.wiremock.common.traffic;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Pure, stateless traffic classification and source-token normalization rules with zero WireMock or
 * I/O dependencies.
 */
public final class TrafficRules {

    private static final String CASUAL_URL_PREFIX = "/__casual/";
    private static final String ASYNC_URL_PREFIX = "/__async/";
    private static final Pattern SAFE_SOURCE_PATTERN = Pattern.compile("^[a-zA-Z0-9.:_-]{1,253}$");
    private static final Pattern SAFE_PROTOCOL_LABEL = Pattern.compile("^[a-z0-9._-]{1,64}$");

    private TrafficRules() {}

    /**
     * Immutable snapshot of protocol-detection signals extracted at the adapter edge.
     *
     * @param explicitProtocol value of {@code X-WireMock-Protocol}, or {@code ""} if absent
     * @param url request URL path, or {@code ""} if absent
     * @param hasCasualHeader whether any Casual protocol header is present
     * @param hasAsyncHeader whether any Async protocol header is present
     * @param asyncProtocol value of {@code X-Async-Protocol}, or {@code ""} if absent
     * @param legacyAsyncProtocol value of {@code X-WireMock-Async-Protocol}, or {@code ""} if absent
     * @param contentType value of {@code Content-Type}, or {@code ""} if absent
     * @param hasGrpcHeader whether {@code X-Grpc-Service} is present
     */
    public record ProtocolSignals(
            String explicitProtocol,
            String url,
            boolean hasCasualHeader,
            boolean hasAsyncHeader,
            String asyncProtocol,
            String legacyAsyncProtocol,
            String contentType,
            boolean hasGrpcHeader) {

        public ProtocolSignals {
            Objects.requireNonNull(explicitProtocol, "explicitProtocol must not be null");
            Objects.requireNonNull(url, "url must not be null");
            Objects.requireNonNull(asyncProtocol, "asyncProtocol must not be null");
            Objects.requireNonNull(legacyAsyncProtocol, "legacyAsyncProtocol must not be null");
            Objects.requireNonNull(contentType, "contentType must not be null");
        }
    }

    /**
     * Detects a strictly bounded {@link TrafficProtocol} from extracted request signals.
     *
     * @param signals extracted request signals
     * @return bounded {@link TrafficProtocol}
     */
    public static TrafficProtocol detectProtocol(ProtocolSignals signals) {
        Objects.requireNonNull(signals, "signals must not be null");
        if (!signals.explicitProtocol().isBlank()) {
            return TrafficProtocol.parse(signals.explicitProtocol());
        }
        if (signals.hasCasualHeader() || signals.url().startsWith(CASUAL_URL_PREFIX)) {
            return TrafficProtocol.CASUAL;
        }
        if (isAsyncSignal(signals)) {
            return resolveAsyncProtocol(signals);
        }
        if (isGrpcSignal(signals)) {
            return TrafficProtocol.GRPC;
        }
        return TrafficProtocol.HTTP;
    }

    /**
     * Detects the canonical lowercase protocol wire label from extracted request signals.
     *
     * <p>Recognized protocols return {@link TrafficProtocol#wireLabel()}. For unrecognized explicit
     * protocol tokens, safe lowercase tokens matching {@code ^[a-z0-9._-]{1,64}$} are preserved for
     * backward compatibility; unsafe or overlong values collapse to {@code "unknown"}.
     *
     * @param signals extracted request signals
     * @return lowercase protocol label
     */
    public static String detectProtocolLabel(ProtocolSignals signals) {
        TrafficProtocol protocol = detectProtocol(signals);
        if (protocol != TrafficProtocol.UNKNOWN) {
            return protocol.wireLabel();
        }
        String candidate = extractExplicitCandidate(signals);
        return sanitizeCustomLabel(candidate);
    }

    /**
     * Selects the normalized caller IP/token using precedence:
     * {@code X-Forwarded-For} (first hop) -&gt; {@code X-Real-IP} -&gt; socket client IP.
     *
     * @param forwardedForHeader {@code X-Forwarded-For} header value, or {@code ""} if absent
     * @param realIpHeader {@code X-Real-IP} header value, or {@code ""} if absent
     * @param socketClientIp socket client IP, or {@code ""} if absent
     * @return normalized caller IP/token, or {@code ""} if none is valid
     */
    public static String selectClientIp(String forwardedForHeader, String realIpHeader, String socketClientIp) {
        Objects.requireNonNull(forwardedForHeader, "forwardedForHeader must not be null");
        Objects.requireNonNull(realIpHeader, "realIpHeader must not be null");
        Objects.requireNonNull(socketClientIp, "socketClientIp must not be null");

        if (!forwardedForHeader.isEmpty()) {
            String firstHop = forwardedForHeader.split(",", 2)[0];
            String normalized = normalizeSourceToken(firstHop);
            if (!normalized.isEmpty()) {
                return normalized;
            }
        }
        if (!realIpHeader.isEmpty()) {
            String normalized = normalizeSourceToken(realIpHeader);
            if (!normalized.isEmpty()) {
                return normalized;
            }
        }
        return normalizeSourceToken(socketClientIp);
    }

    /**
     * Normalizes a raw IP or host token by stripping ports, IPv6 brackets/zones, canonicalizing
     * extended loopback notation, and rejecting unsafe characters.
     *
     * @param raw non-null raw IP/host string
     * @return normalized token, or {@code ""} if blank, {@code "unknown"}, or invalid
     */
    public static String normalizeSourceToken(String raw) {
        Objects.requireNonNull(raw, "raw must not be null");
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "unknown".equalsIgnoreCase(trimmed)) {
            return "";
        }

        String host = stripHostDecorations(trimmed);
        if (host.isEmpty()) {
            return "";
        }

        int zoneIdx = host.indexOf('%');
        if (zoneIdx > 0) {
            host = host.substring(0, zoneIdx);
        }

        if ("0:0:0:0:0:0:0:1".equals(host)) {
            host = "::1";
        }

        return SAFE_SOURCE_PATTERN.matcher(host).matches() ? host : "";
    }

    /**
     * Classifies traffic into a bounded {@link TrafficType}.
     *
     * @param fault whether the event produced a simulated fault
     * @param proxied whether the event was forwarded to an upstream proxy
     * @param matched whether the event matched a stub mapping
     * @return classified {@link TrafficType}
     */
    public static TrafficType classifyTrafficType(boolean fault, boolean proxied, boolean matched) {
        if (fault) {
            return TrafficType.FAULT;
        }
        if (proxied) {
            return TrafficType.PROXIED;
        }
        return matched ? TrafficType.STUBBED : TrafficType.UNMATCHED;
    }

    /**
     * Classifies traffic into UI journal verdict categories: {@code "unmatched"}, {@code "proxied"},
     * or {@code "stub"}.
     *
     * @param proxied whether the event was forwarded to an upstream proxy
     * @param matched whether the event matched a stub mapping
     * @return journal verdict key
     */
    public static String classifyJournalVerdict(boolean proxied, boolean matched) {
        if (!matched) {
            return "unmatched";
        }
        return proxied ? "proxied" : "stub";
    }

    private static boolean isAsyncSignal(ProtocolSignals signals) {
        return signals.hasAsyncHeader() || signals.url().startsWith(ASYNC_URL_PREFIX);
    }

    private static boolean isGrpcSignal(ProtocolSignals signals) {
        return signals.hasGrpcHeader()
                || signals.contentType().toLowerCase(Locale.ROOT).contains("application/grpc");
    }

    private static TrafficProtocol resolveAsyncProtocol(ProtocolSignals signals) {
        String candidate = resolveAsyncCandidate(signals);
        return candidate.isEmpty() ? TrafficProtocol.ASYNC : TrafficProtocol.parse(candidate);
    }

    private static String resolveAsyncCandidate(ProtocolSignals signals) {
        if (!signals.asyncProtocol().isBlank()) {
            return signals.asyncProtocol();
        }
        if (!signals.legacyAsyncProtocol().isBlank()) {
            return signals.legacyAsyncProtocol();
        }
        return extractAsyncUrlSegment(signals.url());
    }

    private static String extractExplicitCandidate(ProtocolSignals signals) {
        if (!signals.explicitProtocol().isBlank()) {
            return signals.explicitProtocol();
        }
        return resolveAsyncCandidate(signals);
    }

    private static String extractAsyncUrlSegment(String url) {
        if (!url.startsWith(ASYNC_URL_PREFIX)) {
            return "";
        }
        String sub = url.substring(ASYNC_URL_PREFIX.length());
        int slashIdx = sub.indexOf('/');
        return slashIdx > 0 ? sub.substring(0, slashIdx) : "";
    }

    private static String sanitizeCustomLabel(String candidate) {
        String normalized = candidate.trim().toLowerCase(Locale.ROOT);
        return SAFE_PROTOCOL_LABEL.matcher(normalized).matches() ? normalized : TrafficProtocol.UNKNOWN.wireLabel();
    }

    private static String stripHostDecorations(String trimmed) {
        if (trimmed.startsWith("[")) {
            int closeIdx = trimmed.indexOf(']');
            return closeIdx > 1 ? trimmed.substring(1, closeIdx) : "";
        }
        if (trimmed.indexOf('.') >= 0) {
            int firstColon = trimmed.indexOf(':');
            if (firstColon > 0 && trimmed.indexOf(':', firstColon + 1) < 0) {
                return trimmed.substring(0, firstColon);
            }
        }
        return trimmed;
    }
}
