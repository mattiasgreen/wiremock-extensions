package com.github.mattiasgreen.wiremock.async.core;

import java.util.Objects;

/**
 * Closed algebraic sum type representing the outcome of mediating an asynchronous message
 * into a WireMock {@code ServeEvent}. Collapses nullable {@code proxiedFrom} and
 * {@code asyncError} fields into mutually exclusive, valid states.
 */
public sealed interface MediationOutcome {

    int statusCode();

    String responseBody();

    /**
     * Local mock reply, publish confirmation, or unmatched acknowledgement.
     */
    record Direct(int statusCode, String responseBody) implements MediationOutcome {
        public Direct {
            Objects.requireNonNull(responseBody, "responseBody must not be null");
        }
    }

    /**
     * Successfully bridged/proxied to an upstream broker target.
     */
    record Bridged(int statusCode, String responseBody, String proxiedFrom) implements MediationOutcome {
        public Bridged {
            Objects.requireNonNull(responseBody, "responseBody must not be null");
            Objects.requireNonNull(proxiedFrom, "proxiedFrom must not be null");
            if (proxiedFrom.isBlank()) {
                throw new IllegalArgumentException("proxiedFrom must not be blank for Bridged outcome");
            }
        }
    }

    /**
     * Upstream proxy failure (HTTP 502) carrying both the attempted target and structured error detail.
     */
    record ProxyError(int statusCode, String responseBody, String proxiedFrom, String errorDetail)
            implements MediationOutcome {
        public ProxyError {
            Objects.requireNonNull(responseBody, "responseBody must not be null");
            Objects.requireNonNull(proxiedFrom, "proxiedFrom must not be null");
            Objects.requireNonNull(errorDetail, "errorDetail must not be null");
            if (errorDetail.isBlank()) {
                throw new IllegalArgumentException("errorDetail must not be blank for ProxyError outcome");
            }
        }

        public static ProxyError badGateway(String proxiedFrom, String errorDetail, String responseBody) {
            return new ProxyError(502, responseBody, proxiedFrom, errorDetail);
        }
    }

    /**
     * Constructs the appropriate {@link MediationOutcome} variant from normalized optional fields.
     */
    static MediationOutcome of(int statusCode, String responseBody, String proxiedFrom, String asyncError) {
        String safeBody = Objects.requireNonNull(responseBody, "responseBody must not be null");
        String safeProxied = Objects.requireNonNull(proxiedFrom, "proxiedFrom must not be null");
        String safeError = Objects.requireNonNull(asyncError, "asyncError must not be null");
        if (!safeError.isBlank()) {
            return new ProxyError(statusCode, safeBody, safeProxied, safeError);
        }
        if (!safeProxied.isBlank()) {
            return new Bridged(statusCode, safeBody, safeProxied);
        }
        return new Direct(statusCode, safeBody);
    }
}
