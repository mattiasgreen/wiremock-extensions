package com.github.mattiasgreen.wiremock.casual.core;

import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import se.laz.casual.api.flags.ErrorState;

/**
 * Pure mediation rules for WireMock stub priority matching, URL normalization,
 * HTTP-to-XATMI status translation, and log sanitization.
 */
public final class CasualMediationRules {

    public static final int DEFAULT_STUB_PRIORITY = 5;
    public static final int PARKED_STUB_PRIORITY_THRESHOLD = 100;

    private CasualMediationRules() {}

    /**
     * Returns {@code true} if the stub is active (not parked at priority >= 100).
     */
    public static boolean isActiveStub(StubMapping stub) {
        Integer priority = stub.getPriority();
        return priority == null || priority < PARKED_STUB_PRIORITY_THRESHOLD;
    }

    /**
     * Compares two stub mappings by ascending WireMock priority (defaulting to {@value #DEFAULT_STUB_PRIORITY}).
     */
    public static int compareStubPriority(StubMapping a, StubMapping b) {
        int pa = a.getPriority() != null ? a.getPriority() : DEFAULT_STUB_PRIORITY;
        int pb = b.getPriority() != null ? b.getPriority() : DEFAULT_STUB_PRIORITY;
        return Integer.compare(pa, pb);
    }

    /**
     * Finds the highest-priority exact-matching stub preserving original list order for equal priorities.
     */
    public static Optional<StubMapping> findMatchingStub(List<StubMapping> activeMappings, Request request) {
        List<StubMapping> sorted = new ArrayList<>(activeMappings);
        sorted.sort(CasualMediationRules::compareStubPriority);
        return firstExactMatch(sorted, request);
    }

    /**
     * Finds the highest-priority exact-matching stub with later-registered stubs winning ties.
     */
    public static Optional<StubMapping> findMatchingStubLatestFirst(List<StubMapping> activeMappings, Request request) {
        List<StubMapping> sorted = new ArrayList<>(activeMappings);
        Collections.reverse(sorted);
        sorted.sort(CasualMediationRules::compareStubPriority);
        return firstExactMatch(sorted, request);
    }

    private static Optional<StubMapping> firstExactMatch(List<StubMapping> sorted, Request request) {
        for (StubMapping mapping : sorted) {
            if (mapping.getRequest() != null
                    && mapping.getRequest().match(request).isExactMatch()) {
                return Optional.of(mapping);
            }
        }
        return Optional.empty();
    }

    /**
     * Trims a base URL and strips trailing slashes, returning {@link Optional#empty()} if blank.
     */
    public static Optional<String> normalizeOptionalBaseUrl(String baseUrl) {
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
    }

    /**
     * Trims a base URL and strips trailing slashes, falling back to {@code defaultBaseUrl} when blank.
     */
    public static String normalizeBaseUrl(String baseUrl, String defaultBaseUrl) {
        return normalizeOptionalBaseUrl(baseUrl).orElse(defaultBaseUrl);
    }

    /**
     * Maps an HTTP response status code to the canonical Casual ATMI {@link ErrorState}.
     */
    public static ErrorState mapHttpStatusToErrorState(int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            return ErrorState.OK;
        }
        return switch (statusCode) {
            case 400 -> ErrorState.TPEINVAL;
            case 404 -> ErrorState.TPENOENT;
            case 408, 504 -> ErrorState.TPETIME;
            case 429 -> ErrorState.TPELIMIT;
            case 502, 503 -> ErrorState.TPESVCERR;
            default -> ErrorState.TPESVCFAIL;
        };
    }

    /**
     * Maps a Casual ATMI {@link ErrorState} to its corresponding HTTP status code for journal/proxy events.
     */
    public static int mapErrorStateToHttpStatus(ErrorState errorState) {
        return switch (errorState) {
            case OK -> 200;
            case TPENOENT -> 404;
            case TPEINVAL -> 400;
            case TPETIME -> 504;
            case TPESVCERR -> 502;
            default -> 500;
        };
    }

    /**
     * Resolves the effective target Casual TCP port for Admin API requests, preferring the active
     * in-process gateway port when targeting localhost with no port or the default port.
     */
    public static int resolveGatewayPort(
            String host, int requestedPort, int defaultPort, int activeGatewayPort, boolean gatewayPresent) {
        boolean isLocal = host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost");
        if (requestedPort <= 0 || (gatewayPresent && requestedPort == defaultPort && isLocal)) {
            return gatewayPresent ? activeGatewayPort : (requestedPort > 0 ? requestedPort : defaultPort);
        }
        return requestedPort;
    }

    /**
     * Replaces CR/LF characters with spaces to prevent log injection.
     */
    public static String sanitizeLogValue(String value) {
        return value.replace('\r', ' ').replace('\n', ' ');
    }
}
