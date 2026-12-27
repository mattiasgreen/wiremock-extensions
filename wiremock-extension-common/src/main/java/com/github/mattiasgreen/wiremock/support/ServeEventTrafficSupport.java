package com.github.mattiasgreen.wiremock.support;

import com.github.mattiasgreen.wiremock.common.traffic.TrafficProtocol;
import com.github.mattiasgreen.wiremock.common.traffic.TrafficRules;
import com.github.mattiasgreen.wiremock.common.traffic.TrafficType;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.LoggedResponse;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;

/**
 * Shared stateless utility for classifying WireMock {@link ServeEvent}s and normalizing caller
 * source IP tokens across extensions ({@code otel}, {@code json-logging}, and {@code ui}).
 */
public final class ServeEventTrafficSupport {

    private ServeEventTrafficSupport() {}

    /**
     * Extracts the normalized caller IP/token from a WireMock {@link Request}.
     * Precedence: {@code X-Forwarded-For} (first hop) -&gt; {@code X-Real-IP} -&gt; {@code request.getClientIp()}.
     *
     * @param request incoming WireMock request
     * @return normalized caller IP/token, or {@code ""} if unavailable or unsafe
     */
    public static String extractClientIp(Request request) {
        if (request == null) {
            return "";
        }
        return TrafficRules.selectClientIp(
                headerValue(request, "X-Forwarded-For"),
                headerValue(request, "X-Real-IP"),
                nonNull(request.getClientIp()));
    }

    /**
     * Returns the normalized proxy/socket caller IP when valid, or falls back to
     * {@code request.getClientIp()} (or {@code null} when unavailable).
     *
     * @param request incoming WireMock request
     * @return caller IP or {@code null}
     */
    public static String extractClientIpOrRaw(Request request) {
        if (request == null) {
            return null;
        }
        String normalized = extractClientIp(request);
        return normalized.isEmpty() ? request.getClientIp() : normalized;
    }

    /**
     * Normalizes a raw IP or host token by stripping ports, IPv6 brackets/zones, canonicalizing
     * extended loopback notation, and rejecting unsafe characters.
     *
     * @param raw raw IP/host string
     * @return normalized token, or {@code ""} if blank/unknown/invalid
     */
    public static String normalizeSourceToken(String raw) {
        return raw == null ? "" : TrafficRules.normalizeSourceToken(raw);
    }

    /**
     * Detects the normalized lowercase protocol tag for a {@link Request}
     * ({@code http}, {@code casual}, {@code grpc}, {@code kafka}, {@code amqp}, {@code async}, etc.).
     *
     * @param request incoming WireMock request
     * @return lowercase protocol identifier
     */
    public static String detectProtocol(Request request) {
        if (request == null) {
            return TrafficProtocol.HTTP.wireLabel();
        }
        return TrafficRules.detectProtocolLabel(extractProtocolSignals(request));
    }

    /**
     * Returns whether a {@link ServeEvent} produced a WireMock simulated fault.
     *
     * @param event serve event
     * @return {@code true} if response definition or response carries a fault
     */
    public static boolean isFault(ServeEvent event) {
        if (event == null) {
            return false;
        }
        ResponseDefinition respDef = event.getResponseDefinition();
        LoggedResponse response = event.getResponse();
        return (respDef != null && respDef.getFault() != null) || (response != null && response.getFault() != null);
    }

    /**
     * Returns whether a {@link ServeEvent} was forwarded to a live upstream proxy target.
     *
     * @param event serve event
     * @return {@code true} if proxied
     */
    public static boolean isProxied(ServeEvent event) {
        if (event == null) {
            return false;
        }
        return isProxyResponseDefinition(event.getResponseDefinition())
                || isProxyResponseDefinition(stubResponseDefinition(event));
    }

    /**
     * Extracts the upstream proxy base URL for a proxied {@link ServeEvent}, or {@code null}.
     *
     * @param event serve event
     * @return proxy target base URL or {@code null}
     */
    public static String extractTargetUpstream(ServeEvent event) {
        if (event == null) {
            return null;
        }
        String direct = proxyBaseUrlOf(event.getResponseDefinition());
        if (direct != null) {
            return direct;
        }
        return proxyBaseUrlOf(stubResponseDefinition(event));
    }

    /**
     * Classifies a {@link ServeEvent} into OTel/JSON-log traffic type categories:
     * {@code "fault"}, {@code "proxied"}, {@code "stubbed"}, or {@code "unmatched"}.
     *
     * @param event serve event
     * @return traffic type classification
     */
    public static String classifyTrafficType(ServeEvent event) {
        if (event == null) {
            return TrafficType.UNMATCHED.wireLabel();
        }
        return TrafficRules.classifyTrafficType(isFault(event), isProxied(event), event.getWasMatched())
                .wireLabel();
    }

    /**
     * Classifies a {@link ServeEvent} into UI journal filter verdict categories:
     * {@code "unmatched"}, {@code "proxied"}, or {@code "stub"}.
     *
     * @param event serve event
     * @return journal verdict key
     */
    public static String classifyJournalVerdict(ServeEvent event) {
        if (event == null) {
            return TrafficType.UNMATCHED.wireLabel();
        }
        return TrafficRules.classifyJournalVerdict(isProxied(event), event.getWasMatched());
    }

    private static TrafficRules.ProtocolSignals extractProtocolSignals(Request request) {
        return new TrafficRules.ProtocolSignals(
                headerValue(request, "X-WireMock-Protocol"),
                nonNull(request.getUrl()),
                hasAnyHeader(request, "X-Casual-Service", "X-Casual-Queue"),
                hasAnyHeader(
                        request,
                        "X-Async-Channel",
                        "X-Async-Protocol",
                        "X-Async-Destination",
                        "X-WireMock-Async-Protocol"),
                headerValue(request, "X-Async-Protocol"),
                headerValue(request, "X-WireMock-Async-Protocol"),
                headerValue(request, "Content-Type"),
                hasHeader(request, "X-Grpc-Service"));
    }

    private static ResponseDefinition stubResponseDefinition(ServeEvent event) {
        StubMapping stubMapping = event.getStubMapping();
        return stubMapping != null ? stubMapping.getResponse() : null;
    }

    private static boolean isProxyResponseDefinition(ResponseDefinition responseDefinition) {
        return responseDefinition != null
                && (responseDefinition.isProxyResponse() || proxyBaseUrlOf(responseDefinition) != null);
    }

    private static String proxyBaseUrlOf(ResponseDefinition responseDefinition) {
        if (responseDefinition == null) {
            return null;
        }
        String proxyBaseUrl = responseDefinition.getProxyBaseUrl();
        return proxyBaseUrl != null && !proxyBaseUrl.isBlank() ? proxyBaseUrl : null;
    }

    private static HttpHeader findHeader(Request request, String name) {
        HttpHeaders headers = request.getHeaders();
        return headers != null ? headers.getHeader(name) : request.header(name);
    }

    private static String headerValue(Request request, String name) {
        HttpHeader header = findHeader(request, name);
        if (header == null || !header.isPresent()) {
            return "";
        }
        return nonNull(header.firstValue());
    }

    private static boolean hasHeader(Request request, String name) {
        HttpHeader header = findHeader(request, name);
        return header != null && header.isPresent();
    }

    private static boolean hasAnyHeader(Request request, String... names) {
        for (String name : names) {
            if (hasHeader(request, name)) {
                return true;
            }
        }
        return false;
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
